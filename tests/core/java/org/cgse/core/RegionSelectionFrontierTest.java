// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A balanced ring requires unequal production rates and an intact opening carrier. */
public final class RegionSelectionFrontierTest {

    private static long ring(int n, int order, boolean catalyst, boolean sliced, long cap, boolean cancel) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        stock.put("K" + (n - 1), 1L);
        if (catalyst) stock.put("C", 1L);
        // One opening token produces eleven units. Each intermediate
        // transfers a single unit. The final recipe restores the token.
        for (int i = 0; i < n; i++) {
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            var outputs = new LinkedHashMap<String, Long>();
            inputs.add(new GraphRecipe.Slot<>("K" + ((i + n - 1) % n), i == n - 1 ? 11 : 1));
            if (catalyst && i < 2) {
                inputs.add(new GraphRecipe.Slot<>("C", 1));
                outputs.put("C", 1L);
            }
            if (i == 0) outputs.put("P", 1L);
            outputs.put("K" + i, i == 0 ? 11L : 1L);
            String id = "r" + i;
            var recipe = new GraphRecipe<>(id, id, inputs, outputs);
            bindings.put(id, recipe);
            recipes.add(recipe);
        }
        if (order == 1) Collections.reverse(recipes);
        if (order == 2) Collections.shuffle(recipes, new Random(9743));

        var budget = new PlanningBudget(0, cap, cap, 0, 32L << 20, () -> false, () -> 1L);
        try (var work = new RegionSelection<>(new GraphCompiler.Region<>(recipes, true),
                Map.of("P", BigInteger.valueOf(3)), stock, "P", 3, true, true, budget)) {
            if (cancel) {
                while (budget.searchWork() < n * 2L) if (work.step()) throw new AssertionError("fixture ended early");
                budget.cancel();
            }
            if (sliced) {
                if (CountFrontierChecks.finish(budget, 1, work::step) == 0) throw new AssertionError("no yield");
            } else while (!work.step()) {}
            var choice = work.result();
            if (choice == null || !stock.equals(choice.seeds())) throw new AssertionError("starting inventory");
            var flow = PrimitivePlanOracle.summary(PlanStep.repeat(choice.body(), choice.runs()), bindings, new IdentityHashMap<>());
            if (!BigInteger.valueOf(3).equals(flow.delta().get("P"))) throw new AssertionError("delivery");
            for (var e : flow.need().entrySet())
                if (e.getValue().compareTo(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L))) > 0)
                    throw new AssertionError("unfunded " + e);
            for (var e : flow.delta().entrySet())
                if (!e.getKey().equals("P") && e.getValue().signum() != 0) throw new AssertionError("balance " + e);
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("unreleased region");
        }
    }

    public static void main(String[] args) {
        for (int order = 0; order < 3; order++) {
            long paid = ring(1025, order, false, false, 32_768, false);
            if (ring(1025, order, false, true, paid, false) != paid) throw new AssertionError("repeated region service");
            ring(5, order, true, true, 8192, false);
        }
        try {
            ring(19, 2, true, false, 32_768, true);
            throw new AssertionError("ignored cancellation");
        } catch (CancellationException expected) {}
    }
}
