// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** An executable point needs pricing but not a cover of all other assignments. */
public final class CountDeliveryCostTest {
    private static long order(int size, boolean reverse) {
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        var stock = new LinkedHashMap<Integer, Long>();
        for (int i = 1; i <= size; i++) {
            var id = "make" + i;
            recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(i, 1)), Map.of(0, 1L)));
            stock.put(i, 2L);
        }
        if (reverse) Collections.reverse(recipes);
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 128L << 20, () -> false, System::nanoTime);
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), 0, 1, stock, Map.of(),
                Set.of(), Set.of(), false, true, budget, 0)) {
            while (!search.step()) {}
            var plan = search.result();
            if (search.infeasible() || plan == null || !plan.status().executable() ||
                    plan.initialExact().size() != 1 || !plan.initialExact().containsValue(BigInteger.ONE))
                throw new AssertionError("lost one-step delivery");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked delivery memory");
        return budget.peakBytes();
    }

    public static void main(String[] args) {
        // Four times as many disjoint input ports. Allow twice the linear
        // growth for page rounding and changes in the elected producer.
        for (boolean reverse : List.of(false, true)) {
            long small = order(128, reverse);
            long large = order(512, reverse);
            if (large > 2 * 4 * small)
                throw new AssertionError("superlinear success path " + small + " -> " + large);
        }
    }
}
