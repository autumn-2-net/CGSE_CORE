// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** One worker makes starting the next task a deterministic coordinator-yield barrier. */
public final class ForkCancellationAccountingTest {
    private static final int CAP = 64, OWNER = 8, CHILD = 48;
    private static final long WAIT = 10; // Test watchdog only, not a planning deadline.
    private enum Mode { OK, FAILED, CANCEL, STEAL, QUEUED, SHUTDOWN }

    private static PlanningBudget budget(PlanningMemory memory) {
        return new PlanningBudget(0, 4096, 4096, 0, CAP, () -> false, System::nanoTime, true).memory(memory);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void await(CountDownLatch latch) {
        try {
            check(latch.await(WAIT, TimeUnit.SECONDS), "test watchdog expired");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException();
        }
    }

    private static final class Fork implements PlanningScheduler.Work<Integer> {
        final Mode mode;
        final PlanningBudget account;
        final CountDownLatch parent = new CountDownLatch(1), allowFork = new CountDownLatch(1);
        final CountDownLatch entered = new CountDownLatch(1), release = new CountDownLatch(1), closed = new CountDownLatch(1);
        final AtomicInteger calls = new AtomicInteger(), closes = new AtomicInteger();
        CompletableFuture<List<Integer>> pending;
        volatile boolean childOwnsMemory, closedWhileRunning;

        Fork(Mode mode, PlanningBudget root) {
            this.mode = mode;
            account = mode == Mode.STEAL ? root.independentSolve(root::requestCancelled) : root;
        }

        public PlanningBudget activeBudget() { return account; }
        public boolean advance(PlanningScheduler.Slice slice) {
            if (pending != null) return true;
            account.reserve(OWNER);
            parent.countDown();
            await(allowFork);
            Supplier<Integer> job = () -> {
                calls.incrementAndGet();
                account.reserve(CHILD);
                childOwnsMemory = true;
                entered.countDown();
                try {
                    await(release);
                    account.checkpoint();
                    if (mode == Mode.FAILED) throw new IllegalStateException("fixture");
                    return 37;
                } finally {
                    account.release(CHILD);
                    childOwnsMemory = false;
                }
            };
            pending = mode == Mode.STEAL
                    ? slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(job, job))
                    : slice.fork(PlanningBudget.Phase.SOLVE, List.of(job));
            return false;
        }

        public CompletableFuture<?> waitingFor() { return pending; }
        public Integer result() { return pending.join().get(0); }
        public void close() {
            closedWhileRunning = childOwnsMemory;
            closes.incrementAndGet();
            account.release(OWNER);
            closed.countDown();
        }
    }

    private static CompletableFuture<Integer> barrier(PlanningScheduler scheduler, CountDownLatch entered,
                                                      CountDownLatch release) {
        return scheduler.submit(new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                entered.countDown();
                await(release);
                return true;
            }
            public Integer result() { return 1; }
        }, budget(new PlanningMemory(CAP)));
    }

    private static void test(Mode mode) throws Exception {
        var pool = new PlanningMemory(CAP);
        var root = budget(pool);
        var fork = new Fork(mode, root);
        boolean queued = mode == Mode.QUEUED || mode == Mode.SHUTDOWN;
        boolean cancelling = mode == Mode.CANCEL || mode == Mode.STEAL;
        long held = -1;
        boolean doubleAdmitted = false;
        var stopBlocker = new CountDownLatch(1);
        try (var scheduler = new PlanningScheduler(1, 3, 16, 2_000_000L)) {
            try {
                var future = scheduler.submit(fork, root);
                await(fork.parent);
                if (queued) {
                    // FIFO: parent -> blocker -> child. The child cannot start yet.
                    var blocked = new CountDownLatch(1);
                    barrier(scheduler, blocked, stopBlocker);
                    fork.allowFork.countDown();
                    await(blocked);
                    if (mode == Mode.SHUTDOWN) scheduler.close();
                    else future.cancel(false);
                    check(future.isCancelled(), "waiting parent not cancelled");
                    stopBlocker.countDown();
                } else {
                    fork.allowFork.countDown();
                    await(fork.entered);
                    check(pool.used() == OWNER + CHILD, "fixture reservation");
                    if (cancelling) {
                        check(future.cancel(false) && future.isCancelled(), "caller cancellation not immediate");
                        held = pool.used();
                        var competitor = budget(pool);
                        // One byte more than could fit even if the parent's own buffer were released.
                        doubleAdmitted = competitor.tryReserve(CAP - CHILD + 1);
                        competitor.closeMemory();
                    }
                    fork.release.countDown();
                    if (mode == Mode.OK) check(future.get(WAIT, TimeUnit.SECONDS) == 37, "missing child result");
                    if (mode == Mode.FAILED) {
                        try {
                            future.get(WAIT, TimeUnit.SECONDS);
                            throw new AssertionError("lost child failure");
                        } catch (ExecutionException expected) {
                            Throwable cause = expected.getCause();
                            while (cause instanceof CompletionException) cause = cause.getCause();
                            check(cause instanceof IllegalStateException && "fixture".equals(cause.getMessage()), "wrong failure");
                        }
                    }
                }
                if (mode != Mode.SHUTDOWN)
                    barrier(scheduler, new CountDownLatch(0), new CountDownLatch(0)).get(WAIT, TimeUnit.SECONDS);
                await(fork.closed);
                check(fork.pending.isDone(), "child abandoned without terminal signal");
                check(fork.calls.get() == (queued ? 0 : 1), "unexpected supplier invocation");
                check(fork.closes.get() == 1, "cleanup count");
                check(pool.used() == 0 && fork.account.reservedBytes() == 0, "unreleased workspace");
                if (cancelling) {
                    String details = "held=" + held + " competitorAccepted=" + doubleAdmitted +
                            " closedWhileRunning=" + fork.closedWhileRunning;
                    System.out.println(mode + " " + details);
                    check(held >= CHILD && !doubleAdmitted && !fork.closedWhileRunning, details);
                }
            } finally {
                fork.allowFork.countDown();
                fork.release.countDown();
                stopBlocker.countDown();
            }
        }
    }

    private static void failedAdmission() throws Exception {
        var pool = new PlanningMemory(CAP);
        var b = budget(pool);
        b.reserve(OWNER);
        var closed = new AtomicInteger();
        try (var scheduler = new PlanningScheduler(1, 2, 1, 1)) {
            var future = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                public PlanningBudget activeBudget() { throw new IllegalArgumentException("bad account"); }
                public boolean advance(PlanningScheduler.Slice slice) { throw new AssertionError("entered"); }
                public Integer result() { return 0; }
                public void close() { closed.incrementAndGet(); b.release(OWNER); }
            }, b);
            barrier(scheduler, new CountDownLatch(1), new CountDownLatch(0)).get(WAIT, TimeUnit.SECONDS);
            check(future.isCompletedExceptionally() && scheduler.pendingRequests() == 0 &&
                    closed.get() == 1 && pool.used() == 0, "account selection stranded the job");
        }
    }

    private static void overlapping(boolean fail) throws Exception {
        var pool = new PlanningMemory(CAP);
        var b = budget(pool);
        var first = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var late = new CountDownLatch(1);
        var second = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var active = new AtomicInteger();
        try (var scheduler = new PlanningScheduler(2, 2, 1, 1)) {
            var future = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                private final CompletableFuture<Void> pending = new CompletableFuture<>();
                public boolean advance(PlanningScheduler.Slice slice) {
                    b.reserve(OWNER);
                    var visible = slice.fork(List.of(() -> {
                        active.incrementAndGet();
                        b.reserve(CHILD);
                        first.countDown();
                        try { await(release); return 1; }
                        finally { active.decrementAndGet(); b.release(CHILD); }
                    }));
                    await(first);
                    visible.cancel(false);
                    slice.fork(List.of(() -> { second.countDown(); return 1; }));
                    if (fail) throw new IllegalArgumentException("parent failed");
                    return false;
                }
                public Integer result() { throw new AssertionError(); }
                public CompletableFuture<?> waitingFor() { return pending; }
                public void close() {
                    if (active.get() != 0) late.countDown();
                    closes.incrementAndGet();
                    b.release(OWNER);
                    closed.countDown();
                }
            }, b);
            try {
                await(first);
                // A new request can only run after the parent and the second
                // supplier have returned to the pool. The first remains live.
                if (!fail) await(second);
                barrier(scheduler, new CountDownLatch(1), new CountDownLatch(0)).get(WAIT, TimeUnit.SECONDS);
                if (!fail) check(future.cancel(false), "cancel lost");
                check(pool.used() >= CHILD && closes.get() == 0, "forgot an earlier fork");
            } finally { release.countDown(); }
            await(closed);
            if (fail) {
                try { future.get(WAIT, TimeUnit.SECONDS); throw new AssertionError("expected parent failure"); }
                catch (ExecutionException expected) { check(expected.getCause() instanceof IllegalArgumentException, "masked parent failure"); }
            }
            check(closes.get() == 1 && late.getCount() == 1 && pool.used() == 0, "overlap cleanup");
        } finally { release.countDown(); }
    }

    private static void timing() throws Exception {
        var b = budget(new PlanningMemory(CAP));
        var executor = Executors.newSingleThreadExecutor();
        try (var scope = b.work(PlanningBudget.Phase.SOLVE)) {
            boolean rejected = executor.submit(() -> {
                try (var other = b.work(PlanningBudget.Phase.BUILD)) {
                    try { scope.close(); return false; }
                    catch (IllegalStateException expected) { return true; }
                }
            }).get(WAIT, TimeUnit.SECONDS);
            check(rejected, "foreign worker closed both timing scopes");
        } finally { executor.shutdownNow(); b.closeMemory(); }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            failedAdmission();
            overlapping(false);
            overlapping(true);
            timing();
        }
        int failures = 0;
        for (Mode mode : Mode.values()) {
            if (args.length > 0 && !List.of(args).contains(mode.name())) continue;
            try {
                test(mode);
                System.out.println(mode + " PASS");
            } catch (AssertionError problem) {
                failures++;
                System.out.println(mode + " FAIL " + problem.getMessage());
            }
        }
        check(failures == 0, failures + " failing mode(s)");
    }
}
