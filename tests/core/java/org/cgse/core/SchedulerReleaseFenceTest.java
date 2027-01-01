// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** A public fork result can be cancelled or completed independently of the scheduled suppliers. */
public final class SchedulerReleaseFenceTest {
    public static void main(String[] args) throws Exception {
        for (String action : args.length == 0 ? new String[]{"observe", "cancel", "complete"} : args)
            for (boolean steal : new boolean[]{false, true})
                for (boolean early : new boolean[]{false, true}) run(action, steal, early);
        if (args.length == 0) for (boolean fail : new boolean[]{false, true}) overlap(fail);
    }

    private static void overlap(boolean fail) throws Exception {
        var pool = new PlanningMemory(64);
        var budget = new PlanningBudget(0, 8, () -> false).memory(pool);
        var releases = new AtomicInteger();
        var failure = new AssertionError("failed first supplier");
        var order = new PlanningScheduler.Work<Integer>() {
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                budget.reserve(64);
                var first = slice.fork(List.of(() -> {
                    if (pool.used() != 64) throw new AssertionError("First wave lost its buffer");
                    if (fail) throw failure;
                    return 1;
                }));
                slice.fork(List.of(() -> {
                    if (pool.used() != 0 || releases.get() != 2)
                        throw new AssertionError("Release waited for an unrelated supplier");
                    return 2;
                }));
                slice.releaseAfter(slice.fork(List.of()), releases::incrementAndGet);
                if (releases.get() != 1) throw new AssertionError("Empty batch did not settle");
                first.cancel(false);
                slice.releaseAfter(first, () -> {
                    budget.release(64);
                    releases.incrementAndGet();
                });
                return true;
            }
            @Override public Integer result() { return releases.get(); }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 8, Long.MAX_VALUE)) {
            try {
                if (scheduler.submit(order, budget).get(5, TimeUnit.SECONDS) != 2 || fail)
                    throw new AssertionError("Lost release or failure");
            } catch (ExecutionException failed) {
                if (!fail || failed.getCause() != failure) throw failed;
            }
            if (pool.used() != 0 || releases.get() != 2 || scheduler.pendingRequests() != 0)
                throw new AssertionError("Bad overlapping drain");
        }
    }

    private static void run(String action, boolean steal, boolean early) throws Exception {
        var pool = new PlanningMemory(64);
        var budget = new PlanningBudget(0, 8, () -> false).memory(pool);
        int required = steal ? 2 : 1;
        var returned = new AtomicInteger();
        var releases = new AtomicInteger();
        var closes = new AtomicInteger();
        var order = new PlanningScheduler.Work<Integer>() {
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                budget.reserve(64);
                Supplier<Integer> child = () -> {
                    if (budget.reservedBytes() != 64 || pool.used() != 64 || releases.get() != 0)
                        throw new AssertionError("Supplier lost its workspace after " + action);
                    budget.charge(1);
                    return returned.incrementAndGet();
                };
                // One worker keeps all suppliers queued until this transition returns.
                var result = steal ? slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(child, child)) :
                        slice.fork(PlanningBudget.Phase.SOLVE, List.of(child));
                Runnable release = () -> {
                    releases.incrementAndGet();
                    budget.release(64);
                };
                if (early) slice.releaseAfter(result, release);
                boolean settled = switch (action) {
                    case "observe" -> PlanRetention.observe(result).cancel(false);
                    case "cancel" -> result.cancel(false);
                    case "complete" -> result.complete(List.of());
                    default -> throw new IllegalArgumentException(action);
                };
                if (!settled) throw new AssertionError("No external completion");
                if (!early) slice.releaseAfter(result, release);
                return true;
            }
            @Override public Integer result() { return returned.get(); }
            @Override public void close() { closes.incrementAndGet(); }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 8, Long.MAX_VALUE)) {
            if (scheduler.submit(order, budget).get(5, TimeUnit.SECONDS) != required ||
                    releases.get() != 1 || closes.get() != 1 || budget.searchWork() != required ||
                    pool.used() != 0 || budget.reservedBytes() != 0 || scheduler.pendingRequests() != 0)
                throw new AssertionError("Bad drain " + action + " steal=" + steal + " early=" + early);
        }
    }
}
