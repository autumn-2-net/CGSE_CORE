// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** Cancel after the first claim, before the second. A callback holds the
 * cancelling thread at the same point where the public ticket is already done. */
public final class StealingCancelTest {
    static void await(CountDownLatch gate) {
        try {
            if (!gate.await(5, TimeUnit.SECONDS)) throw new AssertionError("missing boundary");
        } catch (InterruptedException ex) { throw new AssertionError(ex); }
    }
    static void run(String mode) throws Exception {
        var pool = new PlanningMemory(256);
        var budget = new PlanningBudget(0, 1000, () -> false).memory(pool);
        boolean stage = mode.startsWith("stage-");
        var active = stage ? new PlanningBudget(0, 1000, () -> false).memory(pool) : budget;
        String issue = mode.substring(mode.indexOf('-') + 1);
        var entered = new CountDownLatch(1);
        var resume = new CountDownLatch(1);
        var drained = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var next = new AtomicInteger();
        var ends = new AtomicInteger();
        var owner = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<List<Integer>> issued;
            public PlanningBudget activeBudget() { return active; }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (issued != null) return true;
                active.reserve(32);
                Supplier<Integer> first = () -> {
                    entered.countDown();
                    await(resume);
                    return 17;
                };
                Supplier<Integer> second = () -> {
                    next.incrementAndGet();
                    active.charge(1);
                    return 23;
                };
                if (issue.equals("plain")) {
                    slice.fork(List.of(first));
                    issued = slice.fork(List.of(second));
                } else {
                    issued = slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(first, second));
                }
                issued.whenComplete((v, e) -> drained.countDown());
                return false;
            }
            public CompletableFuture<?> waitingFor() { return issued; }
            public Integer result() { return issued.join().stream().mapToInt(i -> i).sum(); }
            public void close() { active.release(32); ends.incrementAndGet(); closed.countDown(); }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 8, 10_000_000)) {
            var ticket = scheduler.submit(owner, budget);
            try {
                await(entered);
                if (issue.equals("control")) {
                    resume.countDown();
                    if (ticket.get(5, TimeUnit.SECONDS) != 40) throw new AssertionError("wrong total");
                } else if (issue.equals("budget") || issue.equals("ledger")) {
                    if (issue.equals("ledger")) active.cancel();
                    else budget.cancel();
                    resume.countDown();
                    try {
                        throw new AssertionError("budget cancellation published " + ticket.get(5, TimeUnit.SECONDS));
                    } catch (CancellationException expected) {}
                } else {
                    var callback = ticket.handle((v, e) -> {
                        if (!ticket.isCancelled()) throw new AssertionError("not yet cancelled");
                        resume.countDown();
                        // The worker can drain independently of this callback.
                        await(drained);
                        return true;
                    });
                    if (!ticket.cancel(false)) throw new AssertionError("too late");
                    callback.get(5, TimeUnit.SECONDS);
                }
                await(closed);
                int expected = issue.equals("control") ? 1 : 0;
                System.out.println(mode + " second=" + next + " charged=" + active.nodes() +
                        " closes=" + ends + " held=" + pool.used() + " pending=" + scheduler.pendingRequests());
                if (next.get() != expected || active.nodes() != expected || ends.get() != 1 ||
                        scheduler.pendingRequests() != 0 || active.reservedBytes() != 0 || pool.used() != 0)
                    throw new AssertionError("post-cancellation claim or cleanup: " + mode);
            } finally { resume.countDown(); }
        } finally { active.closeMemory(); }
    }
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "control plain budget steal stage-control stage-plain stage-budget stage-steal stage-ledger".split(" ");
        for (var mode : args) run(mode);
    }
}
