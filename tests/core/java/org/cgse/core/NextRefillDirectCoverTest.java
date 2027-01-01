// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Exact single-material projections of independent input groups and explicit reserves. */
public final class NextRefillDirectCoverTest {
    private static final long WORK = 60_000_000, MEMORY = 64L << 20;
    private static final Map<String, Long> SEEDS = Map.of("raw", 1L, "spare", 1L);

    public static void main(String[] args) {
        oracle();
        guards();
        System.out.println("NextRefillDirectCoverTest PASS: 384 competing bills, reserves, bounds and interruption");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
    }
    private static GraphRecipe<String> recipe(String id, String input, long price, long output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, price)), Map.of("G", output));
    }
    private static long cost(GraphRecipe<String> recipe) { return recipe.inputs().values().iterator().next(); }
    private static long output(GraphRecipe<String> recipe) { return recipe.outputs().get("G"); }
    private static long batches(long amount, GraphRecipe<String> recipe) {
        return (amount + output(recipe) - 1) / output(recipe);
    }
    private static GraphPlan<String> project(List<GraphRecipe<String>> recipes, long amount, Map<String, Long> stock,
                                             Set<String> excluded, PlanningBudget budget) {
        var active = recipes.stream().filter(r -> !excluded.contains(r.id())).toList();
        try (var search = new SeriesBatchAllocation<>(new GraphCompiler<>(active), "G", amount, stock, SEEDS,
                Set.of(), true, false, budget, System.nanoTime())) {
            search.allowBill();
            while (!search.step()) {}
            return search.result();
        }
    }

    private static GraphPlan<String> project(List<GraphRecipe<String>> recipes, long amount, Map<String, Long> stock) {
        var budget = budget();
        var proposal = project(recipes, amount, stock, Set.of(), budget);
        if (budget.reservedBytes() != 0) throw new AssertionError("Projection leaked");
        return Objects.requireNonNull(proposal);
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
            var plan = project(recipes, demand, stock);
            if (!plan.missing().equals(expected) || plan.status().executable() != expected.isEmpty() || !plan.seeds().equals(SEEDS))
                throw new AssertionError("Trial " + i + " expected " + expected + " got " + plan.missing());
            var counts = plan.patternTimes();
            long made = 0;
            for (var recipe : recipes) made += output(recipe) * counts.getOrDefault(recipe.id(), 0L);
            if (made < demand) throw new AssertionError("Lost forced production");
            var paid = new GraphPlan<>("G", demand, false, plan.steps(), plan.recipes(), plan.initialExact(),
                    plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
        }
    }

    private static void guards() {
        var recipes = new ArrayList<>(List.of(recipe("A", "raw", 10, 10), recipe("B", "raw", 6, 6),
                recipe("C", "spare", 2, 11), recipe("D", "raw", 14, 15)));
        var stock = Map.of("raw", 31L, "spare", 1L);
        var filtered = project(recipes, 42, stock, Set.of("D"), budget());
        if (!filtered.missing().equals(Map.of("raw", 12L)) || filtered.patternTimes().containsKey("D"))
            throw new AssertionError("Excluded binding was used");
        var lower = project(recipes, 29, Map.of("raw", 1L, "spare", 1L), Set.of("D"), budget());
        if (!lower.missing().equals(Map.of("raw", 30L))) throw new AssertionError("Lost integer price bound");
        PlanVerifier.verify(lower.fundedForVerification());
        for (String test : List.of("memory", "low-work", "cancel")) {
            var b = budget();
            long held = test.equals("memory") ? MEMORY - 128 : 0;
            b.reserve(held);
            if (test.equals("low-work")) b.charge(WORK - 1);
            try {
                if (test.equals("cancel")) {
                    try (var job = new SeriesBatchAllocation<>(new GraphCompiler<>(recipes), "G", 42, stock, SEEDS,
                            Set.of(), true, false, b, System.nanoTime())) {
                        if (job.step()) throw new AssertionError("No continuation");
                        b.cancel();
                        while (!job.step()) {}
                        throw new AssertionError("Ignored cancellation");
                    }
                } else if (project(recipes, 42, stock, Set.of(), b) != null)
                    throw new AssertionError("Unverified proposal on " + test);
            } catch (CancellationException stopped) {
                if (!test.equals("cancel")) throw stopped;
            } catch (PlanningBudget.Exhausted stop) {
                if (!test.equals("low-work") || stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw stop;
            } finally {
                b.release(held);
                if (b.reservedBytes() != 0 || b.searchWork() > WORK + 1 || b.compilationWork() > WORK) throw new AssertionError("Unbalanced on " + test);
            }
        }
        recipes.add(new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>("G", 1)), Map.of("raw", 1L)));
        if (project(recipes, 42, stock, Set.of(), budget()) != null)
            throw new AssertionError("Treated feedback as an independent terminal input");
    }
}
