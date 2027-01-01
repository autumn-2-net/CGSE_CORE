// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BiConsumer;

/** Cancellation can arrive while a coordinator still owns its current visit. */
public final class SchedulerCancellationTransitionTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"run", "wait", "stage", "legacy", "control",
                "externalRun", "externalWait", "externalLegacy", "externalStage", "externalInitial"} : args) {
            if (mode.equals("legacy") || mode.equals("externalLegacy")) compatibility(mode.equals("legacy"));
            else if (mode.equals("externalStage") || mode.equals("externalInitial"))
                borrowed(mode.equals("externalInitial"));
            else for (boolean borrowed : new boolean[]{false, true}) resume(borrowed, mode);
        }
    }

    private static void borrowed(boolean initial) throws Exception {
        var budget = new PlanningBudget(0, 8, () -> false);
        var active = new PlanningBudget(0, 8, () -> true);
        var closed = new AtomicInteger();
        var order = new PlanningScheduler.Cursor<Integer>() {
            boolean switched = initial;
            @Override public PlanningBudget activeBudget() { return switched ? active : budget; }
            @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                if (switched) throw new AssertionError("Entered cancelled account");
                switched = true;
                return TaskTransition.waiting(new CompletableFuture<Void>() {
                    @Override public CompletableFuture<Void> whenComplete(BiConsumer<? super Void, ? super Throwable> listener) {
                        throw new AssertionError("Parked on a cancelled account");
                    }
                });
            }
            @Override public Integer result() { throw new AssertionError("Cancelled result"); }
            @Override public void close() { closed.incrementAndGet(); }
        };
        try (var scheduler = new PlanningScheduler(1, 1, 8, Long.MAX_VALUE)) {
            var outcome = scheduler.submit(order, budget);
            try {
                throw new AssertionError("Unexpected delivery " + outcome.get(5, TimeUnit.SECONDS));
            } catch (CancellationException stopped) {
                if (closed.get() != 1 || scheduler.pendingRequests() != 0) throw new AssertionError("Leaked stage");
            }
        } finally { active.closeMemory(); }
    }

    private static void compatibility(boolean explicit) throws Exception {
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 8, stop::get);
        try (var scheduler = new PlanningScheduler(1, 1, 8, Long.MAX_VALUE)) {
            var outcome = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                @Override public boolean advance(PlanningScheduler.Slice slice) {
                    if (explicit) budget.cancel();
                    else stop.set(true);
                    return false;
                }
                @Override public CompletableFuture<?> waitingFor() {
                    throw new AssertionError("Legacy cursor was queried after withdrawal");
                }
                @Override public Integer result() { throw new AssertionError("Cancelled result"); }
            }, budget);
            try {
                throw new AssertionError("Unexpected delivery " + outcome.get(5, TimeUnit.SECONDS));
            } catch (CancellationException stopped) {
                if (scheduler.pendingRequests() != 0) throw new AssertionError("Leaked admission");
            }
        }
    }

    private static void resume(boolean borrowed, String mode) throws Exception {
        var memory = new PlanningMemory(64);
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 8, () -> !borrowed && stop.get()).memory(memory);
        var active = borrowed ? new PlanningBudget(0, 8, stop::get).memory(memory) : budget;
        var visits = new AtomicInteger();
        var registrations = new AtomicInteger();
        var closes = new AtomicInteger();
        var dependency = new CompletableFuture<Void>() {
            @Override public CompletableFuture<Void> whenComplete(BiConsumer<? super Void, ? super Throwable> listener) {
                registrations.incrementAndGet();
                if (stop.get()) throw new AssertionError("Registered an already cancelled visit");
                return super.whenComplete(listener);
            }
        };
        boolean control = mode.equals("control");
        boolean parked = mode.equals("wait") || mode.equals("stage") || mode.equals("externalWait");
        try (var scheduler = new PlanningScheduler(1, 1, 8, Long.MAX_VALUE)) {
            var outcome = scheduler.submit(new PlanningScheduler.Cursor<Integer>() {
                @Override public PlanningBudget activeBudget() { return active; }
                @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                    if (visits.incrementAndGet() > 1) return TaskTransition.FINISHED;
                    if (!slice.nextUncharged()) throw new AssertionError("No initial admission");
                    slice.budget().charge(1);
                    active.reserve(32);
                    if (!control) {
                        if (mode.startsWith("external")) stop.set(true);
                        else if (mode.equals("stage")) active.cancel();
                        else budget.cancel();
                    }
                    if (memory.used() != 32 || closes.get() != 0) throw new AssertionError("Closed mid-visit");
                    return parked ? TaskTransition.waiting(dependency) : TaskTransition.RUNNABLE;
                }
                @Override public Integer result() { return visits.get(); }
                @Override public void close() {
                    closes.incrementAndGet();
                    active.release(32);
                }
            }, budget);
            try {
                int delivered = outcome.get(5, TimeUnit.SECONDS);
                if (!control || delivered != 2) throw new AssertionError("Wrong delivery");
            } catch (CancellationException stopped) {
                if (control) throw stopped;
            }
            if (visits.get() != (control ? 2 : 1) || registrations.get() != 0 || dependency.isDone() ||
                    active.searchWork() != 1 || closes.get() != 1 || memory.used() != 0 || scheduler.pendingRequests() != 0)
                throw new AssertionError(mode + " borrowed=" + borrowed + " visits=" + visits +
                        " registrations=" + registrations + " closes=" + closes + " used=" + memory.used());
        } finally {
            if (borrowed) active.closeMemory();
        }
    }
}
