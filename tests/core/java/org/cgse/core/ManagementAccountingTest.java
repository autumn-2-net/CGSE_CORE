// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

public final class ManagementAccountingTest {
    public static void main(String[] args) throws Exception {
        boundary();
        catalog();
        closure();
        for (int workers : new int[] {1, 4}) {
            cursor(workers);
            handoff(workers);
        }
    }

    private static void boundary() {
        var cancelled = new AtomicBoolean();
        var b = new PlanningBudget(0, 1, cancelled::get);
        b.charge(1);
        b.compilationCharge(1);
        var queue = new AnytimeQueue(b);
        queue.add("control");
        for (int i = 0; i < 25; ++i) {
            b.checkpoint();
            b.dispatch(2);
            b.relay();
            try (var turn = queue.select().begin()) { b.checkpoint(); }
        }
        var m = b.managementMetrics();
        require(m.dispatchUnits() >= 50 && m.relays() >= 25 && m.leafTurns() == 25 &&
                m.emptyLeafTurns() == 25, m);
        require(b.searchWork() == 1 && b.compilationWork() == 1, m);
        cancelled.set(true);
        try {
            b.checkpoint();
            throw new AssertionError("Lost cancellation at exhausted budget");
        } catch (java.util.concurrent.CancellationException expected) {}
    }

    private static void catalog() {
        var b = new PlanningBudget(0, 2, () -> false);
        var recipe = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("in", 1)), Map.of("out", 1L));
        var cursor = new CatalogIndex<>(List.of(recipe));
        while (!cursor.step(b)) {}
        require(cursor.result().producers("out").size() == 1 && cursor.step(b), "Lost index at publication");
        require(b.compilationWork() == 2 && b.searchWork() == 0, "End-of-index charged");
    }

    private static void closure() {
        // One seed, one capture, one outcome and one duplicate successor.
        var b = new PlanningBudget(0, 4, () -> false);
        try (var closure = new StateClosure<String>(b, 1,
                state -> StateReturn.exact("same/v1", Map.of(state, 1L)))) {
            require(closure.offer("A"), "Seed rejected");
            while (!closure.step()) {}
            require(closure.coverage().complete() && closure.step(), "Incomplete at exact limit");
            require(b.compilationWork() == 4 && b.searchWork() == 0, "Double-charged successor or finish");
        }
        require(b.reservedBytes() == 0, "Leaked closure");
    }

    private static void cursor(int workers) throws Exception {
        var b = new PlanningBudget(0, 7, () -> false);
        var closed = new CountDownLatch(1);
        try (var scheduler = new PlanningScheduler(workers, 2, 1, 1_000_000)) {
            var work = new PlanningScheduler.Cursor<Integer>() {
                int pos;
                @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                    return switch (++pos) {
                        case 1, 2 -> TaskTransition.RUNNABLE;
                        case 3 -> { b.dispatch(); yield TaskTransition.YIELDED; }
                        case 4 -> { b.charge(7); yield TaskTransition.RUNNABLE; }
                        default -> TaskTransition.FINISHED;
                    };
                }
                @Override public Integer result() { return pos; }
                @Override public void close() { closed.countDown(); }
            };
            require(scheduler.submit(work, b).get(10, TimeUnit.SECONDS) == 5, "Lost transition");
            require(closed.await(10, TimeUnit.SECONDS), "Not drained");
        }
        var m = b.managementMetrics();
        require(m.resumes() == 5 && m.controlResumes() == 3 && m.idleResumes() == 2, m);
        require(m.longestControlRun() == 3 && m.repeatedControlResumes() == 2, m);
        require(m.serviceOverruns() == 1 && m.maxExcessTicks() == 6 * PlanningBudget.WORK_SCALE, m);
        require(m.visits() == 5 && b.searchWork() == 7 && b.compilationWork() == 0, m);
    }

    private static void handoff(int workers) throws Exception {
        var parent = new PlanningBudget(0, 1, () -> false);
        var child = new PlanningBudget(0, 1, () -> false);
        try (var scheduler = new PlanningScheduler(workers, 2, 1, 1_000_000)) {
            var work = new PlanningScheduler.Cursor<Boolean>() {
                boolean ran;
                @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
                    if (ran) return TaskTransition.FINISHED;
                    ran = true;
                    var stage = slice.withBudget(child);
                    require(stage.nextUncharged(), "Lost admission");
                    stage.budget().compilationCharge(1);
                    return TaskTransition.RUNNABLE;
                }
                @Override public Boolean result() { return ran; }
            };
            require(scheduler.submit(work, parent).get(10, TimeUnit.SECONDS), "Lost stage");
        }
        var m = parent.managementMetrics();
        require(m.resumes() == 2 && m.controlResumes() == 0 && m.admissions() == 1, m);
        require(parent.nodes() == 0 && child.compilationWork() == 1, m);
    }

    private static void require(boolean condition, Object evidence) {
        if (!condition) throw new AssertionError(evidence);
    }
}
