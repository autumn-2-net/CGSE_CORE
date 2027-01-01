// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A support lower bound can be tight while the invoice still buys too many lots. */
public final class CountPaidPairTest {
    private static GraphRecipe<String> supply(int i, int side, long a, long b) {
        var output = new LinkedHashMap<String, Long>();
        output.put("m" + i, 1L);
        output.put("z" + side + "_0", a);
        output.put("z" + side + "_1", b);
        var id = "v" + i + side;
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("r" + i, 1)), output);
    }

    private static void check(boolean reverse) {
        // Two m0 require two r0, but only one r0 exists. One more r0 is enough.
        // The paired split (1,1), (1,3), (2,2) supplies all four side requirements exactly.
        var recipes = new ArrayList<>(List.of(
                supply(0, 0, 2, 5), supply(0, 1, 6, 3),
                supply(1, 0, 5, 7), supply(1, 1, 3, 3),
                supply(2, 0, 8, 8), supply(2, 1, 8, 1),
                new GraphRecipe<>("finish", "finish", List.of(
                        new GraphRecipe.Slot<>("m0", 2), new GraphRecipe.Slot<>("z0_0", 23),
                        new GraphRecipe.Slot<>("z0_1", 28), new GraphRecipe.Slot<>("z1_0", 31),
                        new GraphRecipe.Slot<>("z1_1", 14), new GraphRecipe.Slot<>("m1", 4),
                        new GraphRecipe.Slot<>("m2", 4)), Map.of("T", 1L))));
        if (reverse) Collections.reverse(recipes);
        var stock = new LinkedHashMap<String, Long>();
        stock.put("r0", 1L);
        stock.put("r1", 4L);
        stock.put("r2", 4L);
        var budget = new PlanningBudget(0, 1_048_576, 1_048_576, 8192L, 32L << 20,
                () -> false, System::nanoTime);
        try (var search = new CountSupplySearch<>(new GraphCompiler<>(recipes), "T", 1, stock, Set.of(),
                false, budget, System.nanoTime())) {
            while (!search.step()) { }
            var result = search.result();
            if (!search.blocked() || result == null || result.status().executable() ||
                    !result.missingExact().equals(Map.of("r0", BigInteger.ONE)))
                throw new AssertionError(result == null ? "no preview" : result.missingExact().toString());
            PlanVerifier.verify(result.fundedForVerification());
            budget.release(search.takeCharge());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked preview");
    }

    public static void main(String[] args) {
        check(false);
        check(true);
    }
}
