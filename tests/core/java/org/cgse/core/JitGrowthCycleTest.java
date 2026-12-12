// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

/** One shared machine. It finishes paid growth before it processes outstanding conversions.
 * No predicted outputs are accepted until the owner's next physical receipt phase. */
public final class JitGrowthCycleTest implements GraphJobRuntime.Adapter<String> {
    private GraphJobRuntime<String> job;
    private long pendingGrowth, pendingBack, growth, back, capacity, delivered, refundedA, refundedC;
    private boolean rejected;

    private static GraphPlan<String> order() {
        var grow = new GraphRecipe<>("grow", "grow",
                List.of(new GraphRecipe.Slot<>("A", 2), new GraphRecipe.Slot<>("B", 3)), Map.of("C", 3L, "A", 1L));
        var convert = new GraphRecipe<>("back", "back", List.of(new GraphRecipe.Slot<>("C", 1)), Map.of("A", 1L));
        var period = new PlanStep.Sequence(List.of(new PlanStep.Batch("back", 1), new PlanStep.Batch("grow", 1)));
        return new GraphPlan<>("C", 1000, true, new PlanStep.Repeat(period, 500), Map.of("grow", grow, "back", convert),
                Map.of("A", 1L, "B", 1500L, "C", 1L), Map.of("A", 1L, "C", 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    public static void main(String[] args) {
        for (int budget : new int[] {1, 8}) for (int cap : new int[] {16, 64, 500}) {
            int graph = new JitGrowthCycleTest().run(GraphJobRuntime.Backend.GRAPH, budget, cap, false);
            int jit = new JitGrowthCycleTest().run(GraphJobRuntime.Backend.JIT_GRAPH, budget, cap, false);
            check(jit <= graph, "delayed growth regression");
        }
        new JitGrowthCycleTest().run(GraphJobRuntime.Backend.JIT_GRAPH, 1, 16, true);
        System.out.println("JitGrowthCycleTest PASS");
    }

    private int run(GraphJobRuntime.Backend backend, int budget, long cap, boolean recover) {
        var order = order();
        job = new GraphJobRuntime<>(order, order.initial(), Map.of(), Map.of(), backend);
        capacity = cap;
        rejected = !recover;
        int tick = 0;
        for (; !job.finished() && tick < 300; tick++) {
            job.tick(this, tick, budget, () -> 0L);
            if (recover && tick % 4 == 3) job = new GraphJobRuntime<>(job.snapshot());
            if (pendingGrowth > 0) {
                check(job.accept("A", pendingGrowth, false) == pendingGrowth, "growth A");
                check(job.accept("C", 3 * pendingGrowth, false) == 3 * pendingGrowth, "growth C");
                pendingGrowth = 0;
            } else if (pendingBack > 0) {
                check(job.accept("A", pendingBack, false) == pendingBack, "conversion A");
                pendingBack = 0;
            }
        }
        check(job.finished() && rejected && pendingGrowth == 0 && pendingBack == 0, "unfinished");
        check(growth == 500 && back == 500 && delivered == 1000 && refundedA == 1 && refundedC == 1, "conservation");
        System.out.printf("budget=%d cap=%d %s reload=%b ticks=%d pushes=%d checks=%d%n",
                budget, capacity, backend, recover, tick, job.dispatches(), job.checks());
        return tick;
    }

    public long capacity(GraphRecipe<String> recipe, long requested) { return Math.min(requested, capacity); }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        check(recipe.dispatchInputs(runs).equals(inputs), "payment");
        if (recipe.id().equals("grow")) {
            growth += runs;
            pendingGrowth += runs;
        } else {
            if (!rejected && back > growth && growth > 0) {
                rejected = true;
                return GraphJobRuntime.Outcome.REJECTED;
            }
            back += runs;
            pendingBack += runs;
        }
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    public long deliver(String key, long amount) { delivered += amount; return amount; }

    public long refund(String key, long amount) {
        if (key.equals("A")) refundedA += amount;
        if (key.equals("C")) refundedC += amount;
        return amount;
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
