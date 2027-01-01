// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Component contradictions and guarded branch failures have distinct scopes. */
public final class CountComponentRootProofTest {
    private static GraphRecipe<String> recipe(String id, String input, long consume, String output, long produce) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, consume)), Map.of(output, produce));
    }

    private static void check(boolean guarded) throws Exception {
        var compiler = new GraphCompiler<>(List.of(recipe("melt", "T", 1, "F", 7),
                recipe("cast", "F", 7, "I", 1), recipe("grind", "I", 1, "T", 1),
                new GraphRecipe<>("mold_cast", "mold_cast", List.of(new GraphRecipe.Slot<>("F", 7),
                        new GraphRecipe.Slot<>("mold", 1, 1, true, true)), Map.of("I", 1L, "mold", 1L))));
        // Conservation: 7*T + 7*I + F. Six fluid units cannot fund a new T.
        // With seven, the unrestricted model has the explicit cast/grind witness.
        var stock = Map.of("T", 1L << 55, "F", guarded ? 7L : 6L, "mold", Long.MAX_VALUE);
        var budget = new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.create(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(), true, budget);
             var execution = new CountExecution<>(model, budget)) {
            int cast = 0;
            while (!model.recipes.get(cast).id().equals("cast")) cast++;
            int alternate = 0;
            while (!model.recipes.get(alternate).id().equals("mold_cast")) alternate++;
            var restrictions = guarded ? List.of(new ExactLinearProgram.Constraint(Map.of(cast, BigInteger.ONE, alternate, BigInteger.ONE), BigInteger.ZERO)) : List.<ExactLinearProgram.Constraint>of();
            var rows = new ArrayList<>(model.constraints);
            rows.addAll(restrictions);
            var low = new BigInteger[model.recipes.size()];
            Arrays.fill(low, BigInteger.ZERO);
            try (var reduction = new CountReduction(rows, low, new BigInteger[low.length], budget)) {
                while (!reduction.step()) {}
                try (var parts = new CountComponents(reduction.rows(), reduction.lower(), reduction.upper(), budget)) {
                    while (!parts.step()) {}
                    if (!parts.infeasible() || parts.counts() != null) throw new AssertionError("Missed conservation proof");
                }
            }
            try (var branch = new IntegerCountBranch<>(model, execution, "T", 1, stock, Map.of(), Set.of(), false, true,
                    budget, System.nanoTime(), restrictions)) {
                while (branch.state == IntegerCountBranch.State.OPEN)
                    branch.run(List.of(), List.of(), List.of(), null, () -> false);
                if (branch.state != IntegerCountBranch.State.DEAD) throw new AssertionError("Component did not close " + branch.state);
                if (branch.proofContradiction == guarded) throw new AssertionError("Wrong component proof scope guarded=" + guarded + " " + budget.diagnostics());
            }
        }
        try (var search = new IntegerCountSearch<>(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(),
                false, true, budget, System.nanoTime())) {
            while (!search.step()) {}
            if (search.infeasible() == guarded) throw new AssertionError("Root proof lost or local proof escaped");
            if (guarded && search.result() == null) throw new AssertionError("Lost original stock solution");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Reservation leak");
        if (guarded) {
            var b = new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime);
            var work = new GraphPlanningWork<>(compiler, "T", 1, stock, false, true, b);
            try {
                while (!work.step()) {}
                var plan = work.result();
                if (!plan.status().executable()) throw new AssertionError("Guard contaminated feasible root: " + plan.status());
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            } finally { work.close(); }
            if (b.reservedBytes() != 0) throw new AssertionError("Control reservation leak");
        }
    }

    private static void independentSums() {
        int size = 1024;
        var low = new BigInteger[2 * size];
        Arrays.fill(low, BigInteger.ZERO);
        var high = low.clone();
        Arrays.fill(high, BigInteger.ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < size; i++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE, i + size, BigInteger.ONE),
                    BigInteger.ONE));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE.negate(), i + size, BigInteger.ONE.negate()),
                    BigInteger.ONE.negate()));
        }
        var budget = new PlanningBudget(0, 80_000, 8L << 20, () -> false, System::nanoTime);
        try (var components = new CountComponents(rows, low, high, budget)) {
            while (!components.step()) {}
            var values = components.counts();
            if (values == null || components.infeasible()) throw new AssertionError("Disconnected sums not factored");
            for (int i = 0; i < size; i++) {
                if (values[i].signum() < 0 || values[i + size].signum() < 0 ||
                        !values[i].add(values[i + size]).equals(BigInteger.ONE)) throw new AssertionError("Invalid group");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Independent sums leaked");
    }

    public static void main(String[] args) throws Exception {
        independentSums();
        check(false);
        check(true);
        System.out.println("PASS component root closure, guarded scope, feasible control and cleanup");
    }
}
