// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** The first bill sets the purchase key. Inventory cannot fund both copies of a shared input. */
public final class NextRefillDirectCoverTest {
    private static final long WORK = 60_000_000, MEMORY = 64L << 20;
    private static final Map<String, Long> SEEDS = Map.of("raw", 1L, "spare", 1L);

    public static void main(String[] args) {
        oracle();
        guards();
        System.out.println("NextRefillDirectCoverTest PASS: 384 competing bills, reserves, bounds and interruption");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime, true);
    }
    private static GraphRecipe<String> recipe(String id, String input, long price, long output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, price)), Map.of("G", output));
    }
    private static long cost(GraphRecipe<String> recipe) { return recipe.inputs().values().iterator().next(); }
    private static long output(GraphRecipe<String> recipe) { return recipe.outputs().get("G"); }
    private static long batches(long amount, GraphRecipe<String> recipe) {
        return (amount + output(recipe) - 1) / output(recipe);
    }
    private static GraphPlan<String> bill(GraphRecipe<String> recipe, long amount, Map<String, Long> stock) {
        var initial = new LinkedHashMap<>(SEEDS);
        var key = recipe.inputs().keySet().iterator().next();
        long runs = batches(amount, recipe);
        long quantity = 1 + runs * cost(recipe);
        initial.put(key, quantity);
        return new GraphPlan<>("G", amount, false, new PlanStep.Batch(recipe.id(), runs), Map.of(recipe.id(), recipe),
                initial, SEEDS, Map.of(key, quantity - stock.get(key)), GraphPlan.Result.INCOMPLETE_MODEL, 0, 0);
    }

    private static GraphPlan<String> publish(List<GraphRecipe<String>> recipes, long amount, Map<String, Long> stock,
                                               Set<String> excluded) {
        var budget = budget();
        var retained = bill(recipes.get(0), amount, stock);
        var alternative = bill(recipes.get(2), amount, stock);
        try (var merge = new RefillPublication<>(retained, alternative, budget).recheck(
                new RefillWitnessCheck<>(new GraphCompiler<>(recipes), stock, Set.of(), SEEDS, excluded, true, budget))) {
            while (!merge.step()) {}
            return merge.result();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Publication leaked");
        }
    }

    private static void oracle() {
        var random = new Random(20261214);
        for (int i = 0; i < 384; i++) {
            int demand = 5 + random.nextInt(36);
            var recipes = new ArrayList<GraphRecipe<String>>();
            for (int j = 0; j < 4; j++)
                recipes.add(recipe("r" + j, j < 2 ? "raw" : "spare", 1 + random.nextInt(9), 1 + random.nextInt(11)));
            var a = recipes.get(0); var b = recipes.get(1); var c = recipes.get(2); var d = recipes.get(3);
            long raw = random.nextInt((int) (batches(demand, a) * cost(a)));
            long spare = random.nextInt((int) (batches(demand, c) * cost(c)));
            // Inventory includes a final reserve of each ingredient and
            // enough target stock to tempt a spurious zero-production plan.
            var stock = Map.of("raw", raw + 1, "spare", spare + 1, "G", (long) demand);
            long funded = 0, minimum = Long.MAX_VALUE;
            for (long x = 0; x * cost(c) <= spare; x++)
                for (long y = 0; x * cost(c) + y * cost(d) <= spare; y++)
                    funded = Math.max(funded, x * output(c) + y * output(d));
            for (long x = 0; x <= batches(demand, a); x++)
                for (long y = 0; y <= batches(demand, b); y++)
                    if (funded + x * output(a) + y * output(b) >= demand)
                        minimum = Math.min(minimum, x * cost(a) + y * cost(b));
            var expected = minimum <= raw ? Map.<String, Long>of() : Map.of("raw", minimum - raw);
            var plan = publish(recipes, demand, stock, Set.of());
            if (!plan.missing().equals(expected) || plan.feasible() != expected.isEmpty() || !plan.seeds().equals(SEEDS))
                throw new AssertionError("Trial " + i + " expected " + expected + " got " + plan.missing());
            var counts = plan.patternTimes();
            long made = 0;
            for (var recipe : recipes) made += output(recipe) * counts.getOrDefault(recipe.id(), 0L);
            if (made < demand) throw new AssertionError("Lost forced production");
            var paid = new GraphPlan<>("G", demand, false, plan.steps(), plan.recipes(), plan.initialExact(),
                    plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
        }
    }

    private static void guards() {
        var recipes = new ArrayList<>(List.of(recipe("A", "raw", 10, 10), recipe("B", "raw", 6, 6),
                recipe("C", "spare", 2, 11), recipe("D", "raw", 14, 15)));
        var stock = Map.of("raw", 31L, "spare", 1L);
        var filtered = publish(recipes, 42, stock, Set.of("D"));
        if (!filtered.missing().equals(Map.of("raw", 12L)) || filtered.patternTimes().containsKey("D"))
            throw new AssertionError("Excluded binding was used");
        var retained = bill(recipes.get(0), 42, stock);
        for (String test : List.of("lower", "memory", "low-work", "cancel")) {
            var b = budget();
            boolean bound = test.equals("lower");
            var held = bound ? Map.of("raw", 1L, "spare", 1L) : stock;
            var checker = new RefillWitnessCheck<>(new GraphCompiler<>(recipes), held, Set.of(), SEEDS,
                    bound ? Set.of("D") : Set.of(), true, b);
            if (test.equals("low-work")) {
                b.charge(WORK - 32);
                if (checker.directCover(retained) != null) throw new AssertionError("Low budget entered optional work");
                continue;
            }
            long reserved = test.equals("memory") ? MEMORY - 128 : 0;
            b.reserve(reserved);
            // At demand 29 the fractional lower bound is 29, but all
            // remaining raw costs are even. A's three batches are optimal.
            try (var trial = checker.directCover(bound ? bill(recipes.get(0), 29, held) : retained)) {
                if (test.equals("cancel")) {
                    if (trial.step()) throw new AssertionError("Expected a continuation");
                    b.cancel();
                    try { trial.step(); throw new AssertionError("Ignored cancellation"); }
                    catch (CancellationException expected) {}
                } else if (!trial.step() || trial.result() != null) throw new AssertionError("Guard failed " + test);
            }
            b.release(reserved);
            if (b.reservedBytes() != 0) throw new AssertionError("Direct cover leaked");
        }
        recipes.add(new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>("G", 1)), Map.of("raw", 1L)));
        if (!publish(recipes, 42, stock, Set.of()).missing().equals(retained.missing()))
            throw new AssertionError("Entered feedback through a nonterminal input");
    }
}
