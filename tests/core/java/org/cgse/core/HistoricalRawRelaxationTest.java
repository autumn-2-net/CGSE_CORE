// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** An integral representative can hide a fractional original coordinate in the raw relaxation. */
public final class HistoricalRawRelaxationTest {
    private static ExactLinearProgram.Constraint bound(int id, BigInteger value, boolean lower) {
        return new ExactLinearProgram.Constraint(Map.of(id, lower ? ONE.negate() : ONE), lower ? value.negate() : value);
    }

    private static void branch(RecipeCountModel<String> model, Map<String, Long> stock,
                               List<ExactLinearProgram.Constraint> assumptions, int x, int y, boolean inside, PlanningBudget budget) {
        try (var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "T", 1, stock, Map.of(), Set.of(),
                     false, false, budget, 0, assumptions)) {
            CountFrontierChecks.finish(budget, 1, () -> {
                branch.run(List.of(), List.of(), List.of(), null, () -> false);
                return branch.state != IntegerCountBranch.State.OPEN;
            });
            boolean feasible = inside && x == y && x > 0;
            if ((branch.plan != null) != feasible || branch.proofContradiction) {
                throw new AssertionError("branch " + x + "," + y + " " + branch.state);
            }
            if (!feasible) {
                if (!branch.assumptionsClosed) throw new AssertionError("unresolved pinned coordinates " + x + "," + y);
                return;
            }
            PlanVerifier.verifyRuntimeInventory(branch.plan);
            for (var recipe : model.recipes) {
                if (!valueOf(x).equals(branch.plan.patternTimesExact().get(recipe.id()))) {
                    throw new AssertionError("published fractional or unpinned recipe count");
                }
            }
        }
    }

    public static void main(String[] args) {
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, TWO.negate()), ONE),
                new ExactLinearProgram.Constraint(Map.of(0, TWO.negate(), 1, TWO), ONE));
        var recipes = List.of(new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("A", 1L)), Map.of("T", 2L)),
                new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("B", 1L)), Map.of("T", 2L)));
        var stock = Map.of("A", 4L, "B", 4L);
        var budget = new PlanningBudget(0, 20_000_000, 64L << 20, () -> false, System::nanoTime);
        var low = new BigInteger[]{ZERO, ZERO};
        var high = new BigInteger[]{TWO, TWO};
        try (var model = RecipeCountModel.create(new GraphCompiler<>(recipes), "T", 1, stock, Map.of(), Set.of(), Set.of(), false, budget);
             var reduced = new CountReduction(rows, low, high, budget)) {
            while (!reduced.step()) {}
            // 2 |x-y| <= 1 is an equality over integers. Both integral
            // diagonal endpoints remain feasible before the delivery row.
            if (reduced.variables() != 1) throw new AssertionError("missing integer equality");
            for (int i = 0; i <= 2; i++) {
                var value = valueOf(i);
                var full = reduced.expand(new BigInteger[]{value});
                if (!Arrays.equals(full, new BigInteger[]{value, value})) throw new AssertionError("lost diagonal");
            }
            var raw = new ArrayList<>(model.constraints);
            raw.addAll(rows);
            try (var lp = new ExactLinearProgram(2, raw, new BigInteger[]{TWO.negate(), ONE.negate()}, budget)) {
                while (!lp.step()) {}
                var half = new ExactRational(ONE, TWO);
                if (lp.result() != ExactLinearProgram.Result.OPTIMAL ||
                        !Arrays.equals(lp.point(), new ExactRational[]{ExactRational.ZERO, half})) {
                    throw new AssertionError("raw endpoint must be (0,1/2)");
                }
                // Exercise both integer children in the original coordinates,
                // including the assignments that rounding will subsequently exclude.
                for (int x = 0; x <= 2; x++) for (int y = 0; y <= 2; y++) {
                    int owners = 0;
                    for (boolean upperHalf : new boolean[]{false, true}) {
                        var edge = upperHalf ? half.ceil() : half.floor();
                        boolean inside = upperHalf ? y >= edge.intValueExact() : y <= edge.intValueExact();
                        var assumptions = new ArrayList<>(rows);
                        assumptions.add(bound(1, edge, upperHalf));
                        for (boolean lower : new boolean[]{false, true}) {
                            assumptions.add(bound(0, valueOf(x), lower));
                            assumptions.add(bound(1, valueOf(y), lower));
                        }
                        branch(model, stock, assumptions, x, y, inside, budget);
                        if (inside) owners++;
                    }
                    if (owners != 1) throw new AssertionError("overlap or gap");
                }
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("retained branch memory");
        System.out.println("Raw fractional coordinate, exact integer diagonal and 18 pinned branch replays passed");
    }
}
