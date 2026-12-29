// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A subset of unaltered constraints can refute the whole conjunction. */
public final class CountConditioningClosureTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;

    private static GraphRecipe<String> recipe(String name, String input, long amount, String output, long produced) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(input, amount)), Map.of(output, produced));
    }

    public static void main(String[] args) {
        for (String mode : List.of("partial", "positive", "guard", "root")) run(mode);
    }

    private static void run(String mode) {
        boolean guard = mode.equals("guard"), partial = mode.equals("partial"), positive = mode.equals("positive");
        var list = new ArrayList<>(List.of(recipe("x", "A", 2, "P", 1), recipe("y", "A", 1, "P", 1),
                recipe("z", "C", 1, "R", 1)));
        if (partial || positive || guard) list.add(recipe("w", "D", 1, "P", 1));
        long d = positive ? 2 : 1;
        long goal = positive ? 4 : 3;
        var compiler = new GraphCompiler<>(list);
        var stock = Map.of("A", 2L, "C", 1L, "D", d);
        var seeds = Map.of("R", 1L);
        var b = new PlanningBudget(0, 4_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.create(compiler, "P", goal, stock, seeds, Set.of(), Set.of(), false, b);
             var execution = CountExecution.deferred(model, b)) {
            int n = model.recipes.size(), w = -1;
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            Arrays.fill(low, Z);
            Arrays.fill(high, O);
            for (int i = 0; i < n; i++) {
                if (model.recipes.get(i).id().equals("y")) high[i] = BigInteger.TWO;
                if (model.recipes.get(i).id().equals("w")) {
                    w = i;
                    high[i] = BigInteger.valueOf(d);
                    if (positive) low[i] = O;
                }
            }
            if (n != list.size()) throw new AssertionError("recipe missing");
            List<ExactLinearProgram.Constraint> guards = guard ?
                    List.of(new ExactLinearProgram.Constraint(Map.of(w, O), Z)) : List.of();
            if (guard) high[w] = Z;
            var restriction = partial ? new BigInteger[n] : null;
            if (partial) restriction[w] = Z;
            var rows = new ArrayList<>(model.constraints);
            rows.addAll(guards);
            try (var projected = new CountConditioning(rows, low, high, restriction, b)) {
                while (!projected.step()) {}
                if (projected.infeasible() != !(partial || positive) || projected.counts() != null)
                    throw new AssertionError("incorrect projection scope " + mode);
            }
            // y=2 and w=d are a valid full solution in both guessed cases.
            // With no w or a genuine guard w=0 even x=0,y=2 falls short.
            try (var branch = new IntegerCountBranch<>(model, execution, "P", goal, stock, seeds,
                    Set.of(), false, false, b, System.nanoTime(), guards)) {
                BranchTurns.drive(branch);
                if (positive || partial) {
                    if (branch.state != IntegerCountBranch.State.FOUND || branch.assumptionsClosed || branch.proofContradiction)
                        throw new AssertionError("conditioning restriction escaped");
                } else if (branch.state != IntegerCountBranch.State.DEAD || !branch.assumptionsClosed
                        || branch.proofContradiction == guard)
                    throw new AssertionError("exact row subset contradiction lost");
            }
        } finally { if (b.reservedBytes() != 0) throw new AssertionError("budget leak"); }
    }
}
