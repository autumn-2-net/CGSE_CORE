// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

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
        var reduced = ProgramChecks.prune(word, recipes, budget);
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
        inventory(false);
        inventory(true);
        wideSlice();
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace");
    }

    // Reserves overlap a spent input, the target and a completely untouched
    // key. An external input belongs to the opening stock but not to the bill.
    private static void inventory(boolean wide) {
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 1),
                new GraphRecipe.Slot<>("water", 2)), Map.of("T", 1L));
        var recipes = Map.of("make", recipe);
        var seeds = Map.of("A", 1L, "T", wide ? 5L : 2L, "U", 4L);
        var stock = Map.of("A", 2L, "T", 1L, "U", 1L);
        var word = new PlanStep.Batch("make", 3);
        long amount = wide ? Long.MAX_VALUE : 3;
        // Three firings deliver 3 T. A target plus reserve can exceed long.
        var opening = BigInteger.valueOf(amount).add(BigInteger.valueOf(wide ? 2 : -1));
        var expect = Map.of("A", BigInteger.valueOf(4), "T", opening,
                "water", BigInteger.valueOf(6), "U", BigInteger.valueOf(4));
        var debt = Map.of("A", BigInteger.TWO, "T", opening.subtract(BigInteger.ONE), "U", BigInteger.valueOf(3));
        var b = new PlanningBudget(0, 100_000, 16L << 20, () -> false, System::nanoTime);
        var graph = new GraphCompiler.Compiled<>(recipes, Map.of(), List.of());
        try (var assembly = new PlanAssembly<>("T", amount, false, word, recipes, seeds, stock, Set.of("water"),
                graph, b, 0, CatalystPolicy.MINIMAL);
             var candidate = new AllocationSearch.Candidate<>(word, recipes, "T", amount, stock, seeds,
                     Set.of("water"), false, false, true, b, 0)) {
            while (!assembly.step()) {}
            while (!candidate.step()) {}
            if (!candidate.step()) throw new AssertionError("Candidate was reopened");
            for (var plan : List.of(assembly.result(), candidate.plan)) {
                if (!plan.initialExact().equals(expect) || !plan.missingExact().equals(debt) || plan.status().executable())
                    throw new AssertionError("Wrong fixed-program payment " + plan.initialExact() + " " + plan.missingExact());
                var funded = plan.fundedForVerification();
                PlanVerifier.verify(funded);
                if (!wide) PlanVerifier.verifyRuntimeInventory(funded);
                else {
                    try {
                        PlanVerifier.verifyRuntimeInventory(funded);
                        throw new AssertionError("Widened a physical inventory slot");
                    } catch (ArithmeticException expected) { /* Exact pricing, unrepresentable runtime stock. */ }
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Funding workspace");
    }

    private static void wideSlice() {
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("T", 1L));
        var word = new PlanStep.Sequence(Collections.nCopies(50_000, new PlanStep.Batch("make", 1)));
        var budget = new PlanningBudget(0, 64, 8L << 20, () -> false, System::nanoTime);
        try (var candidate = new AllocationSearch.Candidate<>(word, Map.of("make", recipe), "T", 50_000,
                Map.of("A", 50_000L), Map.of(), Set.of(), false, true, false, budget, 0)) {
            if (candidate.step()) throw new AssertionError("Delivered without replay");
            budget.cancel();
            try {
                candidate.step();
                throw new AssertionError("Missed cancellation in a wide sequence");
            } catch (CancellationException expected) { /* The untouched suffix consumes no turns. */ }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased interrupted sequence");
    }

    private static void exact(GraphPlan<String> plan, PlanStep word) {
        if (plan == null || !plan.status().executable() || plan.steps() != word ||
                !plan.patternTimesExact().equals(PlanCountComputation.of(word)))
            throw new AssertionError("assembly changed fixed program");
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
    }
}
