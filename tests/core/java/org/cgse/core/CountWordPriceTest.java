// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Pricing is a property of the verified word, even for lifted or reordered proposals. */
public final class CountWordPriceTest {
    private static final GraphRecipe<String> MAKE = recipe("make", "raw", "p");
    private static final List<GraphRecipe<String>> RULES = List.of(MAKE,
            recipe("part", "raw", "x"), recipe("finish", "x", "p"));

    private static GraphRecipe<String> recipe(String name, String input, String output) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    public static void main(String[] args) {
        for (boolean directFirst : List.of(false, true)) competition(directFirst);
        for (boolean counts : List.of(false, true)) multiplicity(counts);
    }

    private static void competition(boolean directFirst) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 32L << 20, () -> false, System::nanoTime);
        var graph = new GraphCompiler<>(RULES);
        var recipes = graph.countClosure("p", Set.of(), Set.of(), budget).recipes();
        long amount = 123;
        try (var search = new IntegerCountSearch<>(graph, "p", amount, Map.of("raw", amount),
                Map.of(), Set.of(), Set.of(), false, true, budget, 0)) {
            PlanStep direct = new PlanStep.Repeat(new PlanStep.Batch("make", 1), amount);
            PlanStep chain = new PlanStep.Repeat(new PlanStep.Sequence(List.of(
                    new PlanStep.Batch("part", 1), new PlanStep.Batch("finish", 1))), amount);
            for (boolean simple : List.of(directFirst, !directFirst, directFirst)) {
                // An upstream count vector is only a hint at this boundary.
                // Give the cheaper execution a larger hint and replay it in both orders.
                var hint = recipes.stream().map(recipe -> BigInteger.valueOf(
                        recipe.id().equals("make") ? (simple ? 3 * amount : 0) : (simple ? 0 : amount)))
                        .toArray(BigInteger[]::new);
                try (var branch = search.proposal(hint, simple ? direct : chain)) {
                    while (branch.state == IntegerCountBranch.State.OPEN) BranchTurns.drive(branch);
                    PlanVerifier.verify(branch.plan);
                    if (!BigInteger.valueOf(simple ? amount : 2 * amount).equals(branch.witnessExecutions))
                        throw new AssertionError("Unverified hint or lost multiplicity");
                    search.collectSettled(List.of(branch));
                }
            }
            var plan = search.confirmedPlan();
            PlanVerifier.verify(plan);
            if (!plan.patternTimesExact().equals(Map.of("make", BigInteger.valueOf(amount))))
                throw new AssertionError("Hint changed selection " + plan.patternTimesExact());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Witness leak");
    }

    private static void multiplicity(boolean counts) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 32L << 20, () -> false, System::nanoTime);
        var bindings = Map.of("make", MAKE);
        var span = new PlanStep.Sequence(List.of(new PlanStep.Batch("make", 7), new PlanStep.Batch("make", 1)));
        var dormant = new PlanStep.Repeat(span, 0);
        var wide = BigInteger.ONE.shiftLeft(90).add(BigInteger.TEN);
        var repeated = new PlanStep.Repeat(span, 3);
        var word = new PlanStep.Sequence(List.of(span, span, repeated, new PlanStep.Batch("make", 0),
                dormant, new PlanStep.Sequence(List.of(span)), new PlanStep.Repeat(span, 1),
                PlanStep.batch("make", wide), repeated));
        // 1 + 1 + 3 + 0 + 1 + 1 + 3 uses of the same eight executions.
        var expected = wide.add(BigInteger.valueOf(80));
        try (var fold = SummaryComputation.priced(word, bindings, budget, counts)) {
            while (!fold.step()) { /* resume */ }
            var value = fold.pricedResult();
            if (!value.executions().equals(expected) || !value.summary().delta("p").equals(expected) ||
                    !value.summary().required("raw").equals(expected))
                throw new AssertionError("Incorrect composed price " + value);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Fold leak");
    }
}
