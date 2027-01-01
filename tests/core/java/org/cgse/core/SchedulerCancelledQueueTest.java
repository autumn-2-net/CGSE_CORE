// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

/** Cancelled orders never started. Their queue slots must not reject the next step of a live order. */
public final class SchedulerCancelledQueueTest {
    private static final class Gate implements BooleanSupplier {
        final AtomicBoolean armed = new AtomicBoolean();
        final CountDownLatch entered = new CountDownLatch(1), resume = new CountDownLatch(1);

        public boolean getAsBoolean() {
            if (armed.compareAndSet(true, false)) {
                entered.countDown();
                try {
                    if (!resume.await(5, TimeUnit.SECONDS)) throw new AssertionError("blocked worker");
                } catch (InterruptedException failure) {
                    throw new AssertionError(failure);
                }
            }
            return false;
        }
    }

    private static class Simple implements PlanningScheduler.Work<Integer> {
        public boolean advance(PlanningScheduler.Slice slice) { return true; }
        public Integer result() { return 7; }
    }

    private static PlanningBudget budget(PlanningMemory memory) {
        return new PlanningBudget(0, 100_000, () -> false).memory(memory);
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }

    private static void run(String mode) throws Exception {
        boolean wake = mode.equals("wake");
        boolean graph = mode.equals("control") || mode.equals("resume");
        int capacity = wake ? 3 : 2;
        int cancellations = mode.equals("control") ? 0 : capacity * 2;
        var memory = new PlanningMemory(64L << 20);
        var gate = new Gate();
        var account = new PlanningBudget(0, 100_000, 100_000, 8192, 32L << 20, gate, System::nanoTime).memory(memory);
        var closed = new AtomicInteger();
        var signal = new CompletableFuture<Void>();
        try (var scheduler = new PlanningScheduler(1, capacity, 1, 100_000_000)) {
            // If present, the first request is already parked by the time the only worker enters the gate.
            CompletableFuture<Integer> other = wake ? scheduler.submit(new Simple() {
                public boolean advance(PlanningScheduler.Slice slice) { return signal.isDone(); }
                public CompletableFuture<?> waitingFor() { return signal; }
            }, budget(memory)) : null;

            CompletableFuture<?> primary;
            if (graph) {
                var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("r", 1)), Map.of("t", 1L));
                var work = new GraphPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "t", 1, Map.of("r", 1L),
                        false, true, account);
                gate.armed.set(true);
                primary = scheduler.submit(work, account);
            } else {
                gate.armed.set(true);
                primary = scheduler.submit(new Simple() {
                    CompletableFuture<List<Integer>> branch;
                    public boolean advance(PlanningScheduler.Slice slice) {
                        Supplier<Integer> task = () -> 7;
                        if (mode.equals("fork")) branch = slice.fork(List.of(task));
                        if (mode.equals("steal")) branch = slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(task, task));
                        return true;
                    }
                    public Integer result() { return branch == null ? 7 : branch.join().get(0); }
                }, account);
            }
            try {
                check(gate.entered.await(5, TimeUnit.SECONDS), "worker never entered");
                for (int i = 0; i < cancellations; i++) {
                    var cancelled = budget(memory);
                    cancelled.reserve(8);
                    var ticket = scheduler.submit(new Simple() {
                        public boolean advance(PlanningScheduler.Slice slice) { throw new AssertionError("cancelled work ran"); }
                        public void close() { cancelled.release(8); closed.incrementAndGet(); }
                    }, cancelled);
                    check(ticket.cancel(false), "order " + i + " not admitted");
                    check(scheduler.pendingRequests() == capacity - 1, "admission was not returned");
                }
                System.out.println(mode + " cancelled=" + cancellations + " retired=" + closed + " held=" + memory.used());
                if (wake) signal.complete(null);
                if (mode.equals("submit")) other = scheduler.submit(new Simple(), budget(memory));
                if (mode.equals("memory")) check(memory.used() == 0 && closed.get() == cancellations,
                        "never-started orders retained their memory after cancellation");
            } finally {
                gate.resume.countDown();
            }
            Object answer = primary.get(5, TimeUnit.SECONDS);
            if (graph) {
                var plan = (GraphPlan<?>) answer;
                check(plan.status().executable() && plan.patternTimes().equals(Map.of("make", 1L)), "known solution lost");
                PlanVerifier.verify(plan);
            } else check(answer.equals(7), "owner result lost");
            if (other != null) check(other.get(5, TimeUnit.SECONDS) == 7, "ready work dropped");
            check(closed.get() == cancellations && memory.used() == 0 && scheduler.pendingRequests() == 0,
                    "unfinished disposal");
        }
    }

    public static void main(String[] args) throws Exception {
        for (var mode : args.length == 0 ? new String[]{"control","resume","submit","wake","fork","steal","memory"} : args)
            run(mode);
    }
}
