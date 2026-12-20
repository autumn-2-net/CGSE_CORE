// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Fixed-count recovery when a long component can pay a whole lot,
 * or only a seed is available. The schedule must use each count exactly. */
public final class CountCompleteBatchTest {
    public static void main(String[] args) {
        for (int length : new int[]{16, 128, 512}) {
            var counts = new LinkedHashMap<GraphRecipe<String>, BigInteger>();
            var stock = new HashMap<String, Long>();
            int opening = 19, total = length + opening;
            stock.put("P", (long) opening);
            counts.put(recipe("fresh", "P", 1, "R", 1), valueOf(opening));
            counts.put(recipe("finish", "R", 1, "G", 1), valueOf(total));
            // If all transfers wait for the funded head, each action fires
            // once. Starting at the other end instead sends a wave of
            // singletons through the whole chain on every successive scan.
            counts.put(recipe("join", "M" + length, total, "R", total), ONE);
            for (int i = length; i > 0; i--) {
                String key = "M" + i;
                stock.put(key, 1L);
                counts.put(recipe("arc" + i, i == 1 ? "R" : "M" + (i - 1), 1, key, 1),
                        valueOf(opening + i - 1));
            }
            for (int order = 0; order < 4; order++) {
                var recipes = new ArrayList<>(counts.keySet());
                if (order != 0) Collections.shuffle(recipes, new Random(1433387L + order));
                exercise(recipes, counts, stock, total);
            }
        }
        // Neither operation can pay its entire count. A single paid
        // period starts from the one token and can be repeated exactly.
        var start = recipe("send", "R", 1, "A", 1);
        var end = new GraphRecipe<>("return", "return", List.of(new GraphRecipe.Slot<>("A", 1)),
                Map.of("G", 1L, "R", 1L));
        long n = 1_000_000_045_169L;
        for (var order : List.of(List.of(start, end), List.of(end, start)))
            exercise(order, Map.of(start, valueOf(n), end, valueOf(n)), Map.of("R", 1L), n);
        System.out.println("CountCompleteBatchTest passed whole lots and seed-only returns");
    }

    private static GraphRecipe<String> recipe(String id, String in, int use, String out, long give) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, use)), Map.of(out, give));
    }

    private static void exercise(List<GraphRecipe<String>> recipes, Map<GraphRecipe<String>, BigInteger> counts,
                                 Map<String, Long> stock, long amount) {
        var budget = new PlanningBudget(0, 300_000, 300_000, 8192, 64L << 20, () -> false, System::nanoTime, true);
        var quantities = recipes.stream().map(counts::get).toArray(BigInteger[]::new);
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        var expected = new LinkedHashMap<String, BigInteger>();
        for (var r : recipes) {
            catalog.put(r.id(), r);
            expected.put(r.id(), counts.get(r));
        }
        var goal = Map.of("G", valueOf(amount));
        try (var input = CountScheduleInput.fixed(recipes, goal, stock, Set.of(), budget);
             var topology = new CountScheduleTopology<>(input, quantities, budget, true)) {
            while (!topology.step()) {}
            try (var order = CountSchedule.componentBalanced(input, quantities, topology.result(), budget, 8)) {
                while (!order.step()) {}
                if (order.witness() == null || order.completedPasses() != 0)
                    throw new AssertionError("Missed a fully paid pass for " + recipes.size() + " recipes");
                var paid = PlanVerifier.initialExact(order.witness(), catalog, "G", amount, Map.of());
                paid.forEach((key, qty) -> {
                    if (qty.compareTo(valueOf(stock.getOrDefault(key, 0L))) > 0)
                        throw new AssertionError("Spent future stock of " + key);
                });
                var plan = new GraphPlan<>("G", amount, false, order.witness(), catalog, paid, Map.of(),
                        Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                if (!plan.patternTimesExact().equals(expected)) throw new AssertionError("Changed counts");
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Schedule storage leaked");
    }
}
