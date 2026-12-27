// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.IntUnaryOperator;

import org.cgse.core.JitMachineSimulation.*;

/** Private two-stage lines with partial grants and delayed physical receipts. */
public final class JitTerminalGrantTest {
    public static void main(String[] args) {
        for (boolean repeat : new boolean[] {false, true}) {
            for (boolean skip : new boolean[] {false, true}) {
                steady(50, 3, 9, 11, 25, repeat, skip);
                steady(47, 1, 9, 12, 19, repeat, skip);
                // The fourth release takes three times as long. A forecast
                // may postpone the sink briefly but cannot park it until receipt.
                var late = simulate(26, 8, 7, x -> x % 4 == 0 ? 27 : 9,
                        x -> x > 6 ? 3 : 6, repeat, skip, -1);
                if (late.ticks() > 60) throw new AssertionError("Renewed wait " + late);
                simulate(50, 3, 9, x -> 11, x -> 25, repeat, skip, 186);
            }
        }
        System.out.println("Terminal grants, forecast expiry and in-flight reload passed");
    }

    private static void steady(int n, int a, int b, int ta, int tb, boolean repeat, boolean skip) {
        // When q more sink batches fit after this one, at least n-q*b
        // inputs must have arrived. Take the strongest of those release bounds.
        int bound = 0;
        for (int q = 0; q * b < n; q++)
            bound = Math.max(bound, ((n - q * b - 1) / a + 1) * ta + (q + 1) * tb);
        var result = simulate(n, a, b, x -> ta, x -> tb, repeat, skip, -1);
        if (result.ticks() != bound) throw new AssertionError("Bound " + bound + ", got " + result);
    }

    private static GraphRecipe<String> rule(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1L)), Map.of(out, 1L));
    }

    private static Result simulate(int n, int a, int b, IntUnaryOperator ta, IntUnaryOperator tb,
                                   boolean repeat, boolean skip, int restore) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("source", rule("source", "raw", "feed"));
        recipes.put("sink", rule("sink", "feed", "target"));
        int each = repeat ? 1 : n;
        PlanStep root = new PlanStep.Sequence(List.of(
                new PlanStep.Batch("source", each), new PlanStep.Batch("sink", each)));
        if (repeat) root = new PlanStep.Repeat(root, n);
        var plan = new GraphPlan<>("target", n, false, root, recipes, Map.of("raw", (long) n),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var sim = new JitMachineSimulation(plan, GraphJobRuntime.Backend.JIT_GRAPH, Map.of(
                "source", new Provider("A", 1, a, ta, 0),
                "sink", new Provider("B", 1, b, tb, 0)));
        var trace = sim.traceDispatches();
        var result = sim.run(32, 2000, restore, skip, Costs.ZERO, Pump.AFTER, 2, 3);
        for (String id : recipes.keySet())
            if (trace.stream().filter(p -> p.recipe().equals(id)).mapToLong(Dispatch::runs).sum() != n)
                throw new AssertionError(trace);
        if (!result.refunds().isEmpty()) throw new AssertionError(result);
        return result;
    }
}
