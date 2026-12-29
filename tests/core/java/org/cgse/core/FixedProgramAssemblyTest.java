// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** An open allocation may drop an unnecessary turnover. A fixed count
 * certificate, a payment replay or a restored order may not lose it. */
public final class FixedProgramAssemblyTest {
    public static void main(String[] args) {
        var a = new GraphRecipe<>("ab", "ab", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L));
        var b = new GraphRecipe<>("ba", "ba", List.of(new GraphRecipe.Slot<>("B", 1)), Map.of("A", 1L));
        var c = new GraphRecipe<>("use", "use", List.of(new GraphRecipe.Slot<>("C", 1)), Map.of("T", 1L));
        var recipes = Map.of("ab", a, "ba", b, "use", c);
        var stock = Map.of("A", 1L, "C", 1L);
        PlanStep word = new PlanStep.Sequence(List.of(new PlanStep.Batch("ab", 1),
                new PlanStep.Batch("ba", 1), new PlanStep.Batch("use", 1)));
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        var reduced = PlanFlowPruning.optimize(word, recipes, budget);
        if (!PlanCountComputation.of(reduced).keySet().equals(Set.of("use")))
            throw new AssertionError("no alternative vector exercised");
        try (var assembly = new PlanAssembly<>("T", 1, false, word, recipes, Map.of(), stock, Set.of(),
                null, budget, System.nanoTime(), CatalystPolicy.MINIMAL)) {
            while (!assembly.step()) {}
            exact(assembly.result(), word);
        }
        for (var mode : GraphMode.values()) {
            try (var candidate = new AllocationSearch.Candidate<>(word, recipes, "T", 1, stock,
                    Map.of(), Set.of(), false, true, false, budget, System.nanoTime(), mode)) {
                while (!candidate.step()) {}
                if (candidate.witness != word) throw new AssertionError("implicit scheduling at admission");
                exact(candidate.plan, word);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace");
    }

    private static void exact(GraphPlan<String> plan, PlanStep word) {
        if (plan == null || !plan.feasible() || plan.steps() != word ||
                !plan.patternTimesExact().equals(PlanCountComputation.of(word)))
            throw new AssertionError("assembly changed fixed program");
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
    }
}
