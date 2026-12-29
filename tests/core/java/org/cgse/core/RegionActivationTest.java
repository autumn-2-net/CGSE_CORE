// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Full-support activation is a necessary condition only. No order or ratio is assumed. */
public final class RegionActivationTest {
    private static boolean blocked(List<GraphRecipe<Integer>> recipes, Map<Integer, Long> stock, Set<Integer> external) {
        var budget = new PlanningBudget(0, 50_000, 50_000, 8192, 1L << 20, () -> false, System::nanoTime, true);
        var order = new RegionOrder<>(recipes, Set.of(0, 1, 2, 3), stock, external, budget);
        try {
            while (!order.step()) {}
            return order.result() == null && order.blockedSupport();
        } finally {
            order.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased ordering state");
        }
    }

    private static GraphRecipe<Integer> recipe(int id, int from, long cost, int to, long gain) {
        String name = Integer.toString(id);
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(from, cost)), Map.of(to, gain));
    }

    private static void repeatedGains(boolean disconnected) {
        int length = 512;
        var recipes = new ArrayList<GraphRecipe<Integer>>();
        recipes.add(recipe(0, 0, 1, 0, 2));
        for (int i = 1; i < length; i++) recipes.add(recipe(i, i - 1, 5, i, 1));
        if (disconnected) recipes.add(recipe(length, length, 1, length, 2));
        Collections.reverse(recipes);
        var internal = new HashSet<Integer>();
        for (int i = 0; i <= length; i++) internal.add(i);
        var budget = new PlanningBudget(0, 8192, () -> false);
        var order = new RegionOrder<>(recipes, internal, Map.of(0, 1L), Set.of(), budget);
        try {
            CountFrontierChecks.finish(budget, 1, order::step);
            if (order.result() != null || order.blockedSupport() != disconnected)
                throw new AssertionError("full support with repeated upstream gains");
        } finally {
            order.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("unreleased gain frontier");
        }
    }

    public static void main(String[] args) {
        repeatedGains(false);
        repeatedGains(true);
        var cycle = List.of(recipe(0, 0, 1, 0, 2), recipe(1, 0, 5, 1, 1), recipe(2, 1, 1, 0, 1));
        if (!blocked(cycle, Map.of(), Set.of())) throw new AssertionError("Unseeded ring");
        if (blocked(cycle, Map.of(0, 1L), Set.of())) throw new AssertionError("Can repeat the first operation");
        if (blocked(cycle, Map.of(), Set.of(1))) throw new AssertionError("External seed");
        var catalyst = List.of(recipe(0, 0, 1, 0, 1), recipe(1, 0, 2, 1, 1), recipe(2, 1, 1, 0, 1));
        if (!blocked(catalyst, Map.of(0, 1L), Set.of())) throw new AssertionError("A refund is not a gain");

        // Debit before credit. Derive the opening stock from an independent word,
        // including repeated uses of a recipe before another can start.
        var random = new Random(29139);
        for (int trial = 0; trial < 2000; trial++) {
            var recipes = new ArrayList<GraphRecipe<Integer>>();
            int size = 3 + random.nextInt(4);
            for (int i = 0; i < size; i++)
                recipes.add(recipe(i, random.nextInt(4), random.nextInt(5) + 1,
                        random.nextInt(4), random.nextInt(6) + 1));
            var word = new ArrayList<>(recipes);
            for (int i = 0; i < size; i++) word.add(recipes.get(random.nextInt(size)));
            Collections.shuffle(word, random);
            long[] held = new long[4];
            var stock = new HashMap<Integer, Long>();
            for (var step : word) {
                step.inputs().forEach((key, cost) -> {
                    held[key] -= cost;
                    if (held[key] < 0) stock.merge(key, -held[key], Math::max);
                });
                step.outputs().forEach((key, gain) -> held[key] += gain);
            }
            if (blocked(recipes, stock, Set.of())) throw new AssertionError("Rejected legal word " + trial);
        }
    }
}
