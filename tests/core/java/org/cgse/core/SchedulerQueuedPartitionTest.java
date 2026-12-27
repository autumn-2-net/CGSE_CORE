// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;

public final class SchedulerQueuedPartitionTest {
    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(5, TimeUnit.SECONDS)) throw new AssertionError("missed gate");
        } catch (InterruptedException e) { throw new AssertionError(e); }
    }

    public static void main(String[] args) throws Exception {
        for (boolean timed : List.of(false, true)) for (boolean direct : List.of(false, true)) run(timed, direct);
    }

    private static void run(boolean timed, boolean direct) throws Exception {
        var memory = new PlanningMemory(128);
        var budget = new PlanningBudget(0, 1_000, () -> false).memory(memory);
        var entered = new CountDownLatch(1);
        var exit = new CountDownLatch(1);
        var close = new CountDownLatch(1);
        var barrier = new CountDownLatch(1);
        var ran = new AtomicInteger();
        if (timed) budget.enableMetrics();
        try (var scheduler = new PlanningScheduler(1, 1, 64, 1_000_000)) {
            var work = new PlanningScheduler.Work<Integer>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    budget.reserve(32);
                    slice.fork(List.of(ran::incrementAndGet)).whenComplete((value, error) -> {
                        if (PlanRetention.cause(error) instanceof CancellationException) barrier.countDown();
                    });
                    entered.countDown();
                    await(exit);
                    return true;
                }
                public Integer result() { throw new AssertionError("called result on cancelled work"); }
                public void close() { budget.release(32); close.countDown(); }
            };
            var request = scheduler.submit(work, budget);
            try {
                await(entered);
                if (direct) request.cancel(false);
                else budget.cancel();
                await(barrier);
                if (scheduler.pendingRequests() != 0 || memory.used() != 32 || close.getCount() == 0)
                    throw new AssertionError("dropped owner or retained queued partition");
                var replacement = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                    public boolean advance(PlanningScheduler.Slice slice) { return true; }
                    public Integer result() { return 2; }
                }, new PlanningBudget(0, 100, () -> false).memory(memory));
                exit.countDown();
                if (replacement.get(5, TimeUnit.SECONDS) != 2) throw new AssertionError("successor lost");
            } finally { exit.countDown(); }
            await(close);
            if (!request.isCancelled() || ran.get() != 0 || memory.used() != 0) throw new AssertionError("bad disposal");
        }
    }
}
