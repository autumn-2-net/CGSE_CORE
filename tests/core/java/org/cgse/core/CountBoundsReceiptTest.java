// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One paid input contradicts the target, or only a branch banning its recipe. */
public final class CountBoundsReceiptTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control paid poll partial childcontrol child childpoll childpartial".split(" ") : args) sample(mode);
        System.out.println("CountBoundsReceiptTest PASS");
    }

    private static void sample(String mode) {
        boolean child = mode.contains("child");
        long end = run(1_000_000, child, false);
        if (!mode.contains("control"))
            run(end + (mode.contains("partial") ? -1 : mode.contains("poll") ? 1 : 0), child, mode.contains("partial"));
    }

    private static long run(long limit, boolean child, boolean partial) {
        var budget = new PlanningBudget(0, limit, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        var stock = Map.of("ore", child ? 1L : 0L);
        var bake = new GraphRecipe<>("bake", "bake", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("plate", 1L));
        var restriction = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO);
        List<ExactLinearProgram.Constraint> current = child ? List.of(restriction) : List.of();
        try (var model = RecipeCountModel.create(new GraphCompiler<>(List.of(bake)), "plate", 1, stock,
                Map.of(), Set.of(), Set.of(), false, budget);
             var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "plate", 1, stock, Map.of(), Set.of(),
                     false, false, budget, 0, current)) {
            if (model.recipes.size() != 1 || model.constraints.size() != 2)
                throw new AssertionError("expected the plate target and its ore row");
            // One identity-firing check per recipe, then one normalization charge per coefficient.
            long paid = budget.searchWork() + model.recipes.size() + current.size()
                    + model.constraints.stream().mapToLong(row -> row.terms().size()).sum();
            branch.run(8192, List.of(), List.of(), List.of(), null, () -> false);
            System.out.println("limit=" + limit + " paid=" + paid + " spent=" + budget.searchWork() +
                    " blocked=" + (branch.propagating != null && branch.propagating.blocked()) +
                    " state=" + branch.state + " root=" + branch.proofContradiction + " closed=" + branch.assumptionsClosed);
            if (partial) {
                if (branch.proofContradiction || branch.assumptionsClosed || !branch.learnedChoices.isEmpty())
                    throw new AssertionError("premature recipe contradiction");
            } else {
                if (!branch.assumptionsClosed || branch.state != IntegerCountBranch.State.DEAD ||
                        branch.proofContradiction == child || !branch.learnedChoices.contains(new CountConflict(current)))
                    throw new AssertionError("paid constructor contradiction lost or widened");
            }
            return paid;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
    }
}
