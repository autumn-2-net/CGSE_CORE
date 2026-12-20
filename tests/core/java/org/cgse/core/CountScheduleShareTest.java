// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Independent rings draw from one finite feed and return their own or a shared token. */
public final class CountScheduleShareTest {
    private enum Pool { PER_RING, SINGLE, PARTITIONED }

    public static void main(String[] args) {
        for (var pool : Pool.values()) {
            for (long quantity : new long[]{1L, 100_001_001L}) {
                test(pool, quantity, 307);
                test(pool, quantity, 1152);
            }
        }
    }

    private static void test(Pool pool, long quantity, int width) {
        var random = new Random(8389L * width + pool.ordinal());
        var stock = new LinkedHashMap<String, Long>();
        var list = new ArrayList<GraphRecipe<String>>();
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        for (int j = 0; j < width; j++) {
            String token = "tool" + switch (pool) {
                case PER_RING -> j;
                case SINGLE -> 0;
                case PARTITIONED -> j / 10;
            };
            String part = "part" + j, charged = "charged" + j;
            int price = 1 + random.nextInt(19);
            stock.merge("ore", Math.multiplyExact(quantity, price), Math::addExact);
            stock.put(token, switch (pool) {
                case PER_RING -> 1L;
                case SINGLE -> width / 2L;
                case PARTITIONED -> Math.min(quantity, 6);
            });
            inputs.add(new GraphRecipe.Slot<>(part, 1));
            list.add(new GraphRecipe<>(charged, charged, List.of(new GraphRecipe.Slot<>("ore", price),
                    new GraphRecipe.Slot<>(token, 1)), Map.of(charged, 1L)));
            list.add(new GraphRecipe<>(part, part, List.of(new GraphRecipe.Slot<>(charged, 1)),
                    Map.of(part, 1L, token, 1L)));
        }
        // A legal serial witness charges and discharges each tool once per part.
        // Each selected recipe therefore has exactly the same required count.
        list.add(new GraphRecipe<>("finish", "finish", inputs, Map.of("G", 1L)));
        Collections.shuffle(list, random);
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var recipe : list) recipes.put(recipe.id(), recipe);
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 128L << 20,
                () -> false, System::nanoTime, true);
        var compiler = new GraphCompiler<>(list);
        var counts = new BigInteger[list.size()];
        Arrays.fill(counts, BigInteger.valueOf(quantity));
        PlanStep word;
        try (var model = RecipeCountModel.create(compiler, "G", quantity, stock, Map.of(), Set.of(), Set.of(), true, budget);
             var topology = new CountScheduleTopology<>(Objects.requireNonNull(model), counts, budget, true)) {
            while (!topology.step()) {}
            if (!topology.available()) throw new AssertionError("No components");
            try (var schedule = CountSchedule.componentBalanced(model, counts, topology.result(), budget, 512)) {
                while (!schedule.step()) {}
                word = schedule.witness();
                if (word == null) throw new AssertionError("Rejected " + width + "/" + quantity + "/" + pool);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Schedule retained memory");
        var need = PlanVerifier.initialExact(word, recipes, "G", quantity, Map.of());
        need.forEach((key, amount) -> {
            if (amount.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) > 0)
                throw new AssertionError("Extra input " + key + " " + amount);
        });
        var plan = new GraphPlan<>("G", quantity, false, word, recipes, need, Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        if (!plan.patternTimesExact().keySet().equals(recipes.keySet()) ||
                plan.patternTimesExact().values().stream().anyMatch(n -> !n.equals(BigInteger.valueOf(quantity))))
            throw new AssertionError("Lost executions");
    }
}
