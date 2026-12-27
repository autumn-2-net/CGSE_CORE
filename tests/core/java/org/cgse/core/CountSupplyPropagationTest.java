// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** A finite supply bound must reach the cycle before the trail fills with obsolete bounds. */
public final class CountSupplyPropagationTest {
    public static void main(String[] args) {
        for (boolean reversed : List.of(false, true))
            for (int goal : List.of(2, 3)) supply(768, goal, reversed);
        for (boolean funded : List.of(true, false)) startup(funded);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 8L << 20, () -> false, System::nanoTime, true);
    }

    private static void supply(int n, int goal, boolean reversed) {
        // x0 <= 1+x1, x1+x2 <= x0, x1 <= x2 <= ... <= 1.
        // At goal 2 only (2,1,...,1) works. At goal 3 no assignment can.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE.negate()), ONE));
        rows.add(new ExactLinearProgram.Constraint(Map.of(1, ONE, 2, ONE, 0, ONE.negate()), ZERO));
        for (int i = 1; i < n - 1; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, i + 1, ONE.negate()), ZERO));
        // Neither endpoint is known until the propagation queue has
        // already visited the links between demand and supply.
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), BigInteger.valueOf(-goal)));
        rows.add(new ExactLinearProgram.Constraint(Map.of(n - 1, ONE), ONE));
        if (reversed) Collections.reverse(rows);
        var low = new BigInteger[n];
        Arrays.fill(low, ZERO);
        var b = budget();
        try (var search = new CountLcg(rows, low, new BigInteger[n], b, 1_000_000, goal == 3)) {
            while (!search.step()) {}
            if (goal == 2) {
                var answer = search.counts();
                if (answer == null || !answer[0].equals(BigInteger.TWO)) throw new AssertionError(b.diagnostics());
                for (int i = 1; i < n; i++) if (!answer[i].equals(ONE)) throw new AssertionError("wrong supply");
            } else if (!search.infeasible() || CountProof.verify(search.certificate(), 20_000_000) != CountProof.Verdict.VERIFIED) {
                throw new AssertionError(b.diagnostics());
            }
            System.out.println("supply reversed=" + reversed + " goal=" + goal + " work=" + b.nodes() + " peak=" + b.peakBytes());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Count workspace leak");
    }

    private static void startup(boolean funded) {
        // Two thresholds for the same returned key. Gross inputs gate the
        // first firing even though neither recipe has a net consumption of K.
        var actions = List.of(
                new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("K", 5),
                        new GraphRecipe.Slot<>("c", 1)), Map.of("K", 5L, "T", 1L)),
                new GraphRecipe<>("mid", "mid", List.of(new GraphRecipe.Slot<>("K", 2)),
                        Map.of("K", 2L, "c", 1L)),
                new GraphRecipe<>("first", "first", List.of(new GraphRecipe.Slot<>("a", 1)), Map.of("K", 2L)),
                new GraphRecipe<>("second", "second", List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("K", 1L)));
        var stock = Map.of("a", 1L, "b", 3L);
        var b = budget();
        try (var model = RecipeCountModel.forShell(actions, Map.of("T", ONE), stock, Set.of(), b);
             var schedule = new CountSchedule<>(model, new BigInteger[]{ONE, ONE, ONE, funded ? BigInteger.valueOf(3) : ZERO}, b)) {
            while (!schedule.step()) {}
            if ((schedule.witness() != null) != funded) throw new AssertionError(b.diagnostics());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Schedule workspace leak");
    }
}
