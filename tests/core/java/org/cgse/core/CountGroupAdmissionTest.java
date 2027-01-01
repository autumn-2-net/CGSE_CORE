// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A pure permutation of the supplier groups must retain a mixed-width allocation. */
public final class CountGroupAdmissionTest {
    // Each row is an independently known distribution of one stock across three bins.
    private static final int[][] WITNESS = {{26, 1, 18}, {113, 0, 24}, {51, 2, 1}, {2, 0, 11}};
    private static final int[] YIELD = {728, 244, 610, 2524};

    private static void solve(int... order) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var demand = new long[3];
        for (int group : order) {
            var key = "cap" + group;
            for (int bin = 0; bin < demand.length; bin++) {
                var name = "g" + group + "b" + bin;
                recipes.put(name, new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(key, 1)),
                        Map.of("bin" + bin, (long) YIELD[group])));
                stock.merge(key, (long) WITNESS[group][bin], Long::sum);
                demand[bin] += (long) WITNESS[group][bin] * YIELD[group];
            }
        }
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        stock.put("one", 1L);
        inputs.add(new GraphRecipe.Slot<>("one", 1));
        for (int bin = 0; bin < demand.length; bin++) inputs.add(new GraphRecipe.Slot<>("bin" + bin, demand[bin]));
        recipes.put("finish", new GraphRecipe<>("finish", "finish", inputs, Map.of("target", 1L)));

        var b = new PlanningBudget(0, 262144, 128L << 20, () -> false, System::nanoTime);
        var plan = new GraphPlanner<>(new GraphCompiler<>(List.copyOf(recipes.values())))
                .plan("target", 1, stock, false, true, b);
        if (b.reservedBytes() != 0 || !plan.status().executable())
            throw new AssertionError(Arrays.toString(order) + " returned " + plan.status());

        // Replay the selected primitive operations using the actual borrowed inventory.
        var inventory = new HashMap<String, Long>();
        plan.initialExact().forEach((key, count) -> {
            if (count.signum() < 0 || count.longValueExact() > stock.getOrDefault(key, 0L))
                throw new AssertionError("Unfunded " + key);
            inventory.put(key, count.longValueExact());
        });
        execute(plan.steps(), inventory, recipes);
        if (!Long.valueOf(1).equals(inventory.remove("target")) || inventory.values().stream().anyMatch(value -> value != 0L))
            throw new AssertionError("Every stock and every intermediate must be consumed exactly");
    }

    private static void execute(PlanStep step, Map<String, Long> inventory, Map<String, GraphRecipe<String>> recipes) {
        if (step instanceof PlanStep.Batch batch) {
            var recipe = Objects.requireNonNull(recipes.get(batch.recipe()));
            recipe.inputs().forEach((key, count) -> {
                if (inventory.merge(key, -Math.multiplyExact(count, batch.runs()), Math::addExact) < 0)
                    throw new AssertionError("Missing " + key + " before " + recipe.id());
            });
            recipe.outputs().forEach((key, count) ->
                    inventory.merge(key, Math.multiplyExact(count, batch.runs()), Math::addExact));
        } else if (step instanceof PlanStep.Sequence sequence) {
            for (var child : sequence.children()) execute(child, inventory, recipes);
        } else if (step instanceof PlanStep.Repeat repeated) {
            for (long i = 0; i < repeated.times(); i++) execute(repeated.body(), inventory, recipes);
        } else throw new AssertionError("Unexpected step");
    }

    public static void main(String[] args) {
        solve(0, 1, 2, 3);
        solve(1, 0, 2, 3);
        solve(3, 2, 1, 0);
        System.out.println("Mixed-capacity orders returned funded execution sequences in three supplier orders");
    }
}
