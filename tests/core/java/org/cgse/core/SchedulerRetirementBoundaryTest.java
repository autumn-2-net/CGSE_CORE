// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.BiConsumer;
import java.util.function.Supplier;

/** Public scheduler boundaries. No sleeps, reflection, mocked accounts or interrupt assumptions. */
public final class SchedulerRetirementBoundaryTest {
    static final int WAIT = 4;

    private static void check(boolean yes, String what) {
        if (!yes) throw new AssertionError(what);
    }

    private static PlanningBudget budget(PlanningMemory memory) {
        return new PlanningBudget(0, 100_000, () -> false).memory(memory);
    }

    private static void await(CountDownLatch event) {
        try {
            check(event.await(WAIT, TimeUnit.SECONDS), "unreached synchronization point");
        } catch (InterruptedException stopped) {
            Thread.currentThread().interrupt();
            throw new AssertionError(stopped);
        }
    }

    static final class Park implements PlanningScheduler.Work<Integer> {
        final PlanningBudget account;
        final CompletableFuture<?> blocked;
        final CountDownLatch started = new CountDownLatch(1);
        final CountDownLatch closed = new CountDownLatch(1);
        final AtomicInteger releases = new AtomicInteger();
        private boolean held;

        Park(PlanningMemory pool, CompletableFuture<?> blocked) {
            this.blocked = blocked;
            this.account = budget(pool);
        }
        @Override public boolean advance(PlanningScheduler.Slice slice) {
            if (held) throw new AssertionError("unexpected second advance");
            account.reserve(32);
            held = true;
            started.countDown();
            return false;
        }
        @Override public Integer result() { throw new AssertionError("parked"); }
        @Override public CompletableFuture<?> waitingFor() { return blocked; }
        @Override public void close() {
            if (held) account.release(32);
            releases.incrementAndGet();
            closed.countDown();
        }
    }

    private static void closeAdmission() {
        // Java futures run dependent callbacks synchronously in cancel().
        // The scheduler itself is cancelling the first parked order here.
        var pool = new PlanningMemory(1024);
        var scheduler = new PlanningScheduler(1, 2, 64, 10_000_000L);
        var first = new Park(pool, new CompletableFuture<>());
        var second = new Park(pool, new CompletableFuture<>());
        var submitted = new AtomicReference<CompletableFuture<Integer>>();
        var callbackError = new AtomicReference<Throwable>();
        var original = scheduler.submit(first, first.account);
        try {
            await(first.started);
            original.whenComplete((ignored, cause) -> {
                try {
                    var next = scheduler.submit(second, second.account);
                    submitted.set(next);
                    if (!next.isDone()) await(second.started);
                } catch (Throwable failed) {
                    callbackError.set(failed);
                }
            });
            scheduler.close();
            await(first.closed);
            if (callbackError.get() != null) throw new AssertionError("reentrant submit escaped", callbackError.get());
            var next = submitted.get();
            check(next != null, "missing completion callback");
            System.out.println("secondDone=" + next.isDone() + " pending=" + scheduler.pendingRequests() +
                    " used=" + pool.used() + " started=" + (second.started.getCount() == 0));
            check(next.isCompletedExceptionally(), "shutdown let a new parked order escape");
            await(second.closed);
            check(second.started.getCount() == 1, "new workload ran inside close");
            check(first.releases.get() == 1 && second.releases.get() == 1, "cleanup count");
            check(scheduler.pendingRequests() == 0 && pool.used() == 0, "stranded admission or memory");
        } finally {
            var next = submitted.get();
            if (next != null) next.cancel(false);
            original.cancel(false);
            scheduler.close();
        }
    }

    private static void registration() throws Exception {
        var pool = new PlanningMemory(1024);
        var marker = new IllegalStateException("dependency refused registration");
        var broken = new CompletableFuture<Void>() {
            @Override public CompletableFuture<Void> whenComplete(BiConsumer<? super Void, ? super Throwable> callback) {
                throw marker;
            }
        };
        var work = new Park(pool, broken);
        try (var scheduler = new PlanningScheduler(1, 1, 64, 10_000_000L)) {
            var future = scheduler.submit(work, work.account);
            try {
                future.get(WAIT, TimeUnit.SECONDS);
                throw new AssertionError("registration unexpectedly succeeded");
            } catch (ExecutionException failed) {
                check(failed.getCause() == marker, "lost dependency error");
            }
            await(work.closed);
            check(work.releases.get() == 1 && scheduler.pendingRequests() == 0 && pool.used() == 0, "cleanup");
        }
    }

    private static void refused() throws Exception {
        var pool = new PlanningMemory(1024);
        var first = new Park(pool, new CompletableFuture<>());
        var marker = new IllegalStateException("rejected cleanup failed");
        var b = budget(pool);
        b.reserve(64);
        var rejected = new PlanningScheduler.Work<Integer>() {
            @Override public boolean advance(PlanningScheduler.Slice slice) { throw new AssertionError(); }
            @Override public Integer result() { throw new AssertionError(); }
            @Override public void close() { b.release(64); throw marker; }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 64, 10_000_000L)) {
            var original = scheduler.submit(first, first.account);
            await(first.started);
            var refused = scheduler.submit(rejected, b);
            try {
                refused.get(WAIT, TimeUnit.SECONDS);
                throw new AssertionError("queue refusal lost");
            } catch (ExecutionException failed) {
                var cause = failed.getCause();
                check(cause instanceof PlanningBudget.Exhausted limit &&
                        limit.limit() == PlanningBudget.Limit.QUEUE_LIMIT, "lost queue cause");
                check(Arrays.asList(cause.getSuppressed()).contains(marker), "lost cleanup failure");
            }
            check(pool.used() == 32, "wrong account released");
            original.cancel(false);
            await(first.closed);
            check(pool.used() == 0, "parked workspace leaked");
        }
    }

    private static List<Integer> collect(int workers, boolean mutate, boolean allowNull) throws Exception {
        var parts = new ArrayList<Supplier<Integer>>();
        parts.add(() -> allowNull ? null : 3);
        parts.add(() -> allowNull ? null : 7);
        var work = new PlanningScheduler.Work<List<Integer>>() {
            CompletableFuture<List<Integer>> result;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                if (result != null) return result.isDone();
                result = slice.forkStealing(PlanningBudget.Phase.BUILD, parts);
                // Only one worker in the mutation test, so no supplier can
                // have read the list while the coordinator still owns it.
                if (mutate) parts.clear();
                return false;
            }
            @Override public CompletableFuture<?> waitingFor() { return result; }
            @Override public List<Integer> result() { return result.join(); }
        };
        try (var scheduler = new PlanningScheduler(workers, 1, 64, 10_000_000L)) {
            return scheduler.submit(work,budget(new PlanningMemory(1024))).get(WAIT,TimeUnit.SECONDS);
        }
    }

    private static void stealing() throws Exception {
        var expected = collect(1, false, false);
        var actual = collect(1, true, false);
        System.out.println("stable=" + expected + " cleared=" + actual);
        check(expected.equals(List.of(3,7)) && expected.equals(actual), "partitions disappeared after submission");
    }

    private static void nullResults() throws Exception {
        var direct = collect(2, false, true);
        var stolen = collect(1, false, true);
        check(direct.equals(Arrays.asList(null, null)) && direct.equals(stolen), "null supplier result changed");
    }

    // A parent can reach its own limit or complete while work published
    // through a different projection is still mutating its search state.
    private static void early(boolean limited, boolean cancel) throws Exception {
        var pool = new PlanningMemory(128);
        var account = budget(pool);
        var parent = new CountDownLatch(1);
        var child = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var close = new CountDownLatch(1);
        var calls = new AtomicInteger();
        var premature = new AtomicBoolean();
        var stopped = new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
        var work = new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                account.reserve(8);
                slice.fork(List.of(() -> {
                    account.reserve(64);
                    child.countDown();
                    try { await(release); return 1; }
                    finally { account.release(64); }
                }));
                await(child);
                parent.countDown();
                if (limited) throw stopped;
                return true;
            }
            public Integer result() {
                calls.incrementAndGet();
                if (pool.used() != 8) premature.set(true);
                return 7;
            }
            public Integer limited(PlanningBudget.Exhausted limit) {
                check(limited && limit == stopped, "wrong stop delivered to coordinator");
                return result();
            }
            public void close() { account.release(8); close.countDown(); }
        };
        try (var scheduler = new PlanningScheduler(2, 2, 64, 10_000_000L)) {
            var future = scheduler.submit(work, account);
            try {
                await(parent);
                // Only a returned coordinator thread can run the sentinel.
                var b = budget(pool);
                var turn = new PlanningScheduler.Work<Boolean>() {
                    public boolean advance(PlanningScheduler.Slice s) { return true; }
                    public Boolean result() { return true; }
                };
                scheduler.submit(turn, b).get(WAIT, TimeUnit.SECONDS);
                check(!future.isDone() && pool.used() == 72, "published or retired too soon");
                if (cancel) check(future.cancel(false), "lost cancellation");
            } finally {
                release.countDown();
                await(close);
            }
            if (!cancel) check(future.get(WAIT, TimeUnit.SECONDS) == 7, "wrong outcome");
            check(!premature.get() && calls.get() == (cancel ? 0 : 1),
                    "inspected concurrent state or called a handler after cancellation");
            check(pool.used() == 0, "memory not released");
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"close","steal","nulls","register","refused","early","limited","cancel"};
        for (String test : args) switch (test) {
            case "early" -> early(false, false);
            case "limited" -> early(true, false);
            case "cancel" -> early(true, true);
            case "close" -> closeAdmission();
            case "steal" -> stealing();
            case "nulls" -> nullResults();
            case "register" -> registration();
            case "refused" -> refused();
            default -> throw new IllegalArgumentException(test);
        }
    }
}
