// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A shared output can displace an expensive conversion without spending a second restart token. */
public final class CountSupplyDirectRetryTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            var rules = new ArrayList<GraphRecipe<String>>();
            var direct = new LinkedHashMap<String, Long>();
            direct.put("A", 4L);
            direct.put("B", 6L);
            direct.put("Z0", 1L);
            rules.add(recipe("direct", direct, slot("R", 3), slot("Q", 1), slot("Z4", 1)));
            rules.add(recipe("convert", Map.of("A", 1L), slot("B", 1), slot("R", 5), slot("Q", 5)));
            rules.add(recipe("goal", Map.of("T", 1L), slot("A", 11), slot("B", 10), slot("R", 6)));
            for (int i = 0; i < 4; i++)
                rules.add(recipe("turn" + i, Map.of("Z" + (i + 1), 1L), slot("Z" + i, 1)));
            if (reverse) Collections.reverse(rules);
            var compiler = new GraphCompiler<>(rules);
            for (long available : new long[]{341, 340, 341}) check(compiler, available);
        }
        System.out.println("CountSupplyDirectRetryTest PASS");
    }

    private static void check(GraphCompiler<String> compiler, long available) {
        // A demand is 264. 4x + y >= 264 implies 3x + 5y >= 198.
        // Delivery adds 144 R. Taking x = 66, y = 0 pays the bound,
        // produces enough B and returns the same Z0 after every turn.
        var stock = Map.of("R", available, "Q", 1386L, "Z0", 1L);
        var budget = new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime);
        try (var search = new CountSupplySearch<>(compiler, "T", 24, stock, Set.of(), true, budget, System.nanoTime())) {
            while (!search.step()) {}
            GraphPlan<String> plan = search.result();
            if (plan == null || plan.status().executable() || !plan.missingExact().equals(Map.of("R", BigInteger.valueOf(342 - available))))
                throw new AssertionError("Unused conversion inflated the terminal bill");
            var funded = plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var need = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", 24, plan.seeds());
            need.forEach((key, quantity) -> {
                var paid = BigInteger.valueOf(stock.getOrDefault(key, 0L)).add(plan.missingExact().getOrDefault(key, BigInteger.ZERO));
                if (quantity.compareTo(paid) > 0) throw new AssertionError("Unpaid " + key);
            });
            var word = SequenceSummary.of(plan.steps(), plan.recipes());
            if (!word.delta("T").equals(BigInteger.valueOf(24)) || !word.required("Z0").equals(BigInteger.ONE)
                    || word.delta("Z0").signum() != 0)
                throw new AssertionError("Wrong delivery or missing restart token");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Pricing workspace leaked");
    }

    private static GraphRecipe.Slot<String> slot(String key, long amount) {
        return new GraphRecipe.Slot<>(key, amount);
    }

    @SafeVarargs
    private static GraphRecipe<String> recipe(String id, Map<String, Long> outputs, GraphRecipe.Slot<String>... inputs) {
        return new GraphRecipe<>(id, id, List.of(inputs), outputs);
    }
}