// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** An upstream loan can be paid by one starter and later returns, never by double spending. */
public final class SharedOpeningTest {
    private static final GraphRecipe<String> GOAL = new GraphRecipe<>("goal", "goal", List.of(
            new GraphRecipe.Slot<>("R", 18, 0), new GraphRecipe.Slot<>("B", 56, 1),
            new GraphRecipe.Slot<>("raw", 1, 2)), Map.of("T", 38L));

    private static GraphRecipe<String> row(String id, String from, String to, long units) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1, 0)), Map.of(to, units));
    }

    private static void run(long bath) {
        var left = row("left", "X", "R", 2);
        var right = row("right", "X", "B", 7);
        var compiler = new GraphCompiler<>(List.of(GOAL, row("return", "T", "X", 1), left, right));
        var stock = Map.of("R", 15L, "X", 1L, "B", bath, "raw", 100L);
        // A valid but wasteful word buys 8X in addition to one R.
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("left", 1),
                new PlanStep.Batch("right", 8), new PlanStep.Batch("goal", 1)));
        var recipes = Map.of("left", left, "right", right, "goal", GOAL);
        var initial = PlanVerifier.initialExact(steps, recipes, "T", 37, Map.of());
        var old = new GraphPlan<>("T", 37, true, steps, recipes, initial, Map.of(),
                Map.of("R", 1, "X", 8), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var budget = new PlanningBudget(0, 1 << 18, () -> false);
        try (var attempt = new RefillOpening<>(compiler, old, GOAL, stock, Set.of(),
                Map.of(), Set.of(), true, budget, false)) {
            while (!attempt.step()) { }
            var plan = attempt.result();
            if (bath < 56) {
                // Before any T both producers need the same X. One R cannot
                // cover these two uses, even with a surplus of raw material.
                if (plan != null) throw new AssertionError("Shared X spent twice");
                return;
            }
            if (plan == null || !plan.missingExact().equals(Map.of("R", BigInteger.ONE)))
                throw new AssertionError("Missed single starter");
            var paid = new GraphPlan<>("T", 37, true, plan.steps(), plan.recipes(), plan.initialExact(),
                    plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
            paid.initialExact().forEach((key, q) -> {
                long have = stock.getOrDefault(key, 0L) + (key.equals("R") ? 1 : 0);
                if (q.compareTo(BigInteger.valueOf(have)) > 0) throw new AssertionError("Overdraft " + key);
            });
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked trial");
        }
    }

    public static void main(String[] args) {
        run(55);
        run(56);
    }
}
