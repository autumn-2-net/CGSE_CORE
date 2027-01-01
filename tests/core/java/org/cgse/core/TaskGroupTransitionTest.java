// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

/** A charged RUNNABLE task may still have room in its enclosing algorithm's turn. */
public final class TaskGroupTransitionTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ?
                new String[]{"cancel", "external", "close", "failure", "control", "eof", "notify"} : args) {
            if (mode.equals("eof") || mode.equals("notify")) {
                for (boolean external : new boolean[]{true, false}) endOfStream(mode.equals("notify"), external);
            } else run(mode);
        }
    }

    private static void endOfStream(boolean writer, boolean external) {
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 8, stop::get);
        var closes = new AtomicInteger();
        try (var group = new TaskGroup(budget, budget)) {
            var data = group.topic();
            if (writer) group.add("writer", cursor -> TaskState.FINISHED).writes(data);
            group.add("reader", new TaskGroup.Task() {
                @Override public TaskState step(TaskGroup.Cursor cursor) { throw new AssertionError("No input"); }
                @Override public void close() {
                    closes.incrementAndGet();
                    if (external) stop.set(true);
                    else budget.cancel();
                }
            }).reads(data);
            group.add("peer", cursor -> { throw new AssertionError("Ran after end-of-stream cancellation"); });
            try {
                while (group.step() != TaskState.FINISHED) {}
                throw new AssertionError("Ignored cancellation");
            } catch (CancellationException stopped) {
                if (closes.get() != 1 || group.step() != TaskState.FINISHED || budget.searchWork() != 0)
                    throw new AssertionError("Failed retirement");
            }
        }
    }

    private static void run(String mode) {
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 8, 1024, stop::get, System::nanoTime);
        var owner = new AnytimeQueue(budget);
        owner.add("outer", 8L * PlanningBudget.WORK_SCALE, 0);
        var calls = new AtomicInteger();
        var releases = new AtomicInteger();
        var closes = new AtomicInteger();
        var marker = new IllegalStateException("primary");
        var cleanup = new IllegalArgumentException("cleanup");
        boolean control = mode.equals("control");
        boolean failure = mode.equals("failure");
        boolean cancel = mode.equals("cancel") || mode.equals("external");
        try (var group = new TaskGroup(budget, budget); var turn = owner.select().begin()) {
            var data = group.<Integer>topic();
            group.add("producer", new TaskGroup.Task() {
                @Override public TaskState step(TaskGroup.Cursor cursor) {
                    if (calls.incrementAndGet() > 1) {
                        if (!control) throw new AssertionError("Reentered after " + mode);
                        return TaskState.FINISHED;
                    }
                    budget.charge(1);
                    if (!cursor.offer(data, 32, () -> 1, value -> releases.incrementAndGet()))
                        throw new AssertionError("Payload not reserved");
                    if (mode.equals("cancel")) budget.cancel();
                    if (mode.equals("external")) stop.set(true);
                    if (mode.equals("close") || failure) group.close();
                    if (closes.get() != 0 || releases.get() != 0 || budget.reservedBytes() == 0)
                        throw new AssertionError("Released active task or its payload");
                    if (failure) throw marker;
                    return TaskState.RUNNABLE;
                }
                @Override public void close() {
                    closes.incrementAndGet();
                    if (failure) throw cleanup;
                }
            }).writes(data);
            group.add("reader", cursor -> {
                if (!control || cursor.poll(data).value() != 1) throw new AssertionError("Unexpected reader");
                return TaskState.FINISHED;
            }).reads(data);
            try {
                var state = group.step();
                if (control && (calls.get() != 2 || state != TaskState.RUNNABLE || group.step() != TaskState.FINISHED))
                    throw new AssertionError("Healthy continuation lost its turn");
                if (!control && (state != TaskState.FINISHED || cancel || failure))
                    throw new AssertionError("Lost stop " + mode);
            } catch (CancellationException stopped) {
                if (!cancel) throw stopped;
            } catch (IllegalStateException stopped) {
                if (!failure || stopped != marker || stopped.getSuppressed().length != 1 ||
                        stopped.getSuppressed()[0] != cleanup) throw stopped;
            }
            if (group.step() != TaskState.FINISHED || calls.get() != (control ? 2 : 1) ||
                    closes.get() != 1 || releases.get() != 1 || budget.reservedBytes() != 0 || budget.searchWork() != 1)
                throw new AssertionError("Wrong retirement " + mode);
        }
    }
}
