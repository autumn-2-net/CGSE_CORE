// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Explicit public budget cancellation is separate from cooperative polling of an external BooleanSupplier. */
public final class SchedulerBudgetCancelTest {
    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void await(CountDownLatch event) {
        try {
            check(event.await(5, TimeUnit.SECONDS), "missing synchronization");
        } catch (InterruptedException e) {
            throw new AssertionError(e);
        }
    }

    private static void fence(PlanningScheduler scheduler) throws Exception {
        scheduler.submit(new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice slice) { return true; }
            public Integer result() { return 1; }
        }, new PlanningBudget(0, 100, () -> false)).get(5, TimeUnit.SECONDS);
    }

    private static void run(String mode) throws Exception {
        boolean park = mode.equals("park") || mode.equals("future");
        var memory = new PlanningMemory(128);
        var budget = new PlanningBudget(0, 1000, () -> false).memory(memory);
        var dependency = new CompletableFuture<Void>();
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closed = new CountDownLatch(1);
        var reads = new AtomicInteger();
        var work = new PlanningScheduler.Work<Integer>() {
            public boolean advance(PlanningScheduler.Slice slice) {
                budget.reserve(32);
                if (park) return false;
                slice.fork(List.of(() -> {
                    budget.reserve(16);
                    entered.countDown();
                    try {
                        await(release);
                        return 2;
                    } finally {
                        budget.release(16);
                    }
                }));
                if (mode.equals("limited")) throw new PlanningBudget.Exhausted();
                return true;
            }
            public CompletableFuture<?> waitingFor() { return dependency; }
            public Integer result() { reads.incrementAndGet(); return 3; }
            public Integer limited(PlanningBudget.Exhausted limit) { reads.incrementAndGet(); return 4; }
            public void close() { budget.release(32); closed.countDown(); }
        };
        try (var scheduler = new PlanningScheduler(1, 2, 16, 10_000_000L)) {
            var outcome = scheduler.submit(work, budget);
            try {
                if (park) fence(scheduler);
                else await(entered); // A one-worker pool can only enter after the coordinator yielded.
                check(!outcome.isDone() && memory.used() == (park ? 32 : 48), "bad fixture");
                if (mode.equals("future")) outcome.cancel(false);
                else budget.cancel();
                if (!park) check(memory.used() == 48 && closed.getCount() == 1, "freed a live supplier");
            } finally {
                release.countDown();
            }
            fence(scheduler);
            System.out.println(mode + " outcome=" + outcome + " pending=" + scheduler.pendingRequests()
                    + " used=" + memory.used() + " reads=" + reads);
            check(outcome.isDone(), "explicit cancellation did not wake parked work");
            try {
                throw new AssertionError("cancelled request published " + outcome.get(5, TimeUnit.SECONDS));
            } catch (CancellationException expected) { }
            check(closed.getCount() == 0 && memory.used() == 0 && scheduler.pendingRequests() == 0
                    && reads.get() == 0, "cancelled result or bad cleanup");
        }
    }

    public static void main(String[] args) throws Exception {
        for (var mode : args.length == 0 ? new String[]{"future","park","pending","limited"} : args) run(mode);
    }
}
