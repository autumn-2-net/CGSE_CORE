// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.AbstractList;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

/** A fork begins before cancellation. Its list is still being captured when the next order is admitted. */
public final class SchedulerCancelledWaveTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void await(CountDownLatch gate) {
        try {
            check(gate.await(5, TimeUnit.SECONDS), "missed worker gate");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void run(String mode) throws Exception {
        boolean steal = mode.equals("steal");
        var memory = new PlanningMemory(256);
        var first = new PlanningBudget(0, 1000, () -> false).memory(memory);
        var second = new PlanningBudget(0, 1000, () -> false).memory(memory);
        var copying = new CountDownLatch(1);
        var admitted = new CountDownLatch(1);
        var oldSubmitted = new CountDownLatch(1);
        var liveSubmitted = new CountDownLatch(1);
        var oldClosed = new CountDownLatch(1);
        var stale = new AtomicInteger();
        var live = new AtomicInteger();

        var partitions = new AbstractList<Supplier<Integer>>() {
            public int size() { return steal ? 3 : 2; }
            public Supplier<Integer> get(int i) {
                if (i == 0) { copying.countDown(); await(admitted); }
                return stale::incrementAndGet;
            }
        };
        var owner = new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                first.reserve(48);
                try {
                    if (mode.equals("control")) { copying.countDown(); await(admitted); }
                    else if (steal) slice.forkStealing(PlanningBudget.Phase.SOLVE, partitions);
                    else slice.fork(partitions);
                } finally {
                    oldSubmitted.countDown();
                    await(liveSubmitted);
                }
                return true;
            }
            public Integer result() { throw new AssertionError("cancelled result"); }
            public void close() { first.release(48); oldClosed.countDown(); }
        };
        var successor = new PlanningScheduler.Work<Integer>() {
            CompletableFuture<List<Integer>> result;
            public boolean advance(PlanningScheduler.Slice slice) {
                admitted.countDown();
                await(oldSubmitted);
                try {
                    check(memory.used() == 48, "running old owner closed early");
                    Supplier<Integer> unit = () -> { live.incrementAndGet(); return 7; };
                    result = slice.fork(List.of(unit, unit));
                } finally {
                    liveSubmitted.countDown();
                }
                return true;
            }
            public Integer result() { return result.join().stream().mapToInt(Integer::intValue).sum(); }
        };

        try (var scheduler = new PlanningScheduler(2, 1, 16, 10_000_000)) {
            var old = scheduler.submit(owner, first);
            await(copying);
            check(old.cancel(false) && scheduler.pendingRequests() == 0, "cancel did not release admission");
            var fresh = scheduler.submit(successor, second);
            try {
                check(fresh.get(5, TimeUnit.SECONDS) == 14, "lost partition");
                check(live.get() == 2, "wrong live count");
            } finally {
                await(oldClosed);
                System.out.println(mode + " stale=" + stale + " live=" + live + " used=" + memory.used());
                check(stale.get() == 0 && memory.used() == 0, "cancelled partition ran or leaked");
            }
        }
    }

    public static void main(String[] args) throws Exception {
        for (var mode : args.length == 0 ? new String[]{"control","fork","steal"} : args) run(mode);
    }
}
