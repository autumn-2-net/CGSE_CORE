// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;
import java.util.function.Supplier;

/** Match the delayed release branch in IntegerCountSearch.close() with one coordinator and one worker. */
public final class SchedulerProjectionFenceTest {
    private static void await(CountDownLatch event) {
        try {
            if (!event.await(5, TimeUnit.SECONDS)) throw new AssertionError("missing release");
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new AssertionError(e);
        }
    }

    private static void run(boolean steal, boolean cancel) throws Exception {
        var pool = new PlanningMemory(64);
        var budget = new PlanningBudget(0, 100_000, () -> false).memory(pool);
        var entered = new CountDownLatch(1);
        var proceed = new CountDownLatch(cancel ? 1 : 0);
        var released = new CountDownLatch(1);
        var projectionDone = new AtomicBoolean();
        var visibleAtRelease = new AtomicLong(-1);
        var count = new AtomicInteger();
        var work = new PlanningScheduler.Work<Integer>() {
            private CompletableFuture<List<Integer>> running;
            @Override public boolean advance(PlanningScheduler.Slice slice) {
                budget.reserve(64);
                Supplier<Integer> child = () -> {
                    entered.countDown();
                    await(proceed);
                    return 1;
                };
                running = steal ? slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(child, child)) :
                        slice.fork(List.of(child));
                // A known answer can be returned while optional work is still in flight.
                return !cancel;
            }
            @Override public CompletableFuture<?> waitingFor() { return running; }
            @Override public Integer result() { return 42; }
            @Override public void close() {
                projectionDone.set(running.isDone());
                if (!running.isDone()) running.whenComplete((result, error) -> release());
                else release();
            }
            private void release() {
                visibleAtRelease.set(pool.used());
                budget.release(64);
                count.incrementAndGet();
                released.countDown();
            }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 64, 10_000_000L)) {
            var outcome = scheduler.submit(work, budget);
            try {
                await(entered);
                if (cancel) {
                    if (!outcome.cancel(false) || pool.used() != 64)
                        throw new AssertionError("owner freed before actual child returned");
                    proceed.countDown();
                } else if (outcome.get(5, TimeUnit.SECONDS) != 42) throw new AssertionError("wrong answer");
                await(released);
                System.out.println("steal=" + steal + " cancel=" + cancel + " doneAtClose=" + projectionDone.get() +
                        " globalAtRelease=" + visibleAtRelease.get() + " releases=" + count.get());
                if (!projectionDone.get() || visibleAtRelease.get() != 64 || count.get() != 1 ||
                        pool.used() != 0 || budget.reservedBytes() != 0)
                    throw new AssertionError("job disposed before its result projection settled");
            } finally {
                proceed.countDown();
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"fork", "steal", "forkCancel", "stealCancel"};
        for (String test : args) switch (test) {
            case "fork" -> run(false, false);
            case "steal" -> run(true, false);
            case "forkCancel" -> run(false, true);
            case "stealCancel" -> run(true, true);
            default -> throw new IllegalArgumentException(test);
        }
    }
}
