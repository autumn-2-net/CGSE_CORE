// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** Many upstream ports must not hide a small local count model. */
public final class RegionBoundaryProjectionTest {
    private static GraphRecipe<String> recipe(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static List<GraphRecipe<String>> recipes(int ports) {
        var inputs = new LinkedHashMap<String, Long>();
        inputs.put("A", 1L);
        for (int i = 0; i < ports; i++) inputs.put("feed" + i, 1L);
        return List.of(recipe("grow", inputs, Map.of("B", 2L)), recipe("return", Map.of("B", 1L), Map.of("A", 1L)));
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime); }

    static RecipeCountModel<String> projected(List<GraphRecipe<String>> recipes, Map<String, BigInteger> goals,
                                              Map<String, Long> stock, Set<String> external, PlanningBudget budget) {
        try (var build = new RecipeCountModel.Region<>(recipes, goals, stock, external, budget)) {
            while (!build.step()) {}
            return build.take();
        }
    }

    public static void main(String[] args) {
        for (int ports : new int[] { 255, 256, 600, 1200 }) for (boolean reverse : new boolean[] { false, true }) {
            var recipes = new ArrayList<>(recipes(ports));
            if (reverse) Collections.reverse(recipes);
            Map<String, BigInteger> goals = Map.of("B", BigInteger.valueOf(100));
            Map<String, Long> stock = new LinkedHashMap<>();
            stock.put("A", 1L);
            for (int i = 0; i < ports; i++) stock.put("feed" + i, 100L);
            var budget = budget();
            try (var model = projected(recipes, goals, stock, Set.of(), budget)) {
                check(model != null, "Boundary ports blocked a two-row model");
                check(model.keys.size() == ports + 2 && model.constraints.size() == 2, "Boundary restoration metadata was lost");
                for (int i = 0; i < ports; i++) check(model.external.contains("feed" + i), "Upstream input became a local requirement");
                try (var bounds = new CountBounds(2, model.constraints, budget)) {
                    while (!bounds.step()) {}
                    check(!bounds.blocked(), "Funded growth cycle rejected");
                    var counts = bounds.lowerBounds();
                    check(counts[reverse ? 1 : 0].equals(BigInteger.valueOf(99)) && counts[reverse ? 0 : 1].equals(BigInteger.valueOf(98)),
                            "Wrong exact region counts");
                }
            }
            check(budget.reservedBytes() == 0, "Projected model leaked");
            // Solve and summarize ORIGINAL recipes: none of the upstream
            // consumption may disappear merely because the local rows omit it.
            var byId = new LinkedHashMap<String, GraphRecipe<String>>();
            recipes.forEach(recipe -> byId.put(recipe.id(), recipe));
            var solveBudget = budget();
            try (var counts = new RegionCounts<>(recipes, byId, goals, stock, Set.of(), "B", 100, false, false, solveBudget)) {
                while (!counts.step()) {}
                var result = counts.result();
                check(result != null, "No restored region witness: " + solveBudget.diagnostics());
                for (int i = 0; i < ports; i++) check(result.summary().delta("feed" + i).equals(BigInteger.valueOf(-99)), "Lost upstream consumption");
                var plan = new GraphPlan<>("B", 100, false, result.body(), byId, stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
            check(solveBudget.reservedBytes() == 0, "Restored schedule leaked");
        }
        selectedDeficit();
        rowAndColumnCoverage();
        cancellationAndMemory();
        System.out.println("Region boundary projection: eight original-recipe schedules, row admission, memory and cancellation passed");
    }

    private static GraphRecipe<String> ordered(String id, Map<String, Long> in, Map<String, Long> out) {
        return recipe(id, new TreeMap<>(in), new TreeMap<>(out));
    }

    private static void selectedDeficit() {
        // Each selected recipe conserves the sum of A, B, C, D, E and P.
        // Six available tokens cannot meet a demand of seven. Individual
        // count bounds alone leave all five firing counts unbounded.
        var recipes = List.of(
                ordered("make", Map.of("A", 2L, "B", 1L), Map.of("C", 1L, "D", 1L, "P", 1L)),
                ordered("recover", Map.of("B", 1L, "C", 1L, "D", 1L, "E", 1L), Map.of("A", 1L, "B", 2L, "E", 1L)),
                ordered("move", Map.of("A", 1L), Map.of("E", 1L)),
                ordered("spend", Map.of("E", 1L, "P", 1L), Map.of("A", 1L, "D", 1L)),
                ordered("return", Map.of("D", 1L), Map.of("A", 1L)));
        var byId = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.forEach(recipe -> byId.put(recipe.id(), recipe));
        var goals = Map.of("P", BigInteger.valueOf(7));
        var stock = Map.of("A", 2L, "B", 1L, "C", 2L, "E", 1L, "raw", 1L);
        int checkpoints = 0;
        for (int stop = 0; stop <= checkpoints; stop++) {
            int limit = stop;
            var calls = new AtomicInteger();
            var budget = new PlanningBudget(0, 4_000_000, 64L << 20,
                    () -> calls.incrementAndGet() == limit, System::nanoTime);
            try (var counts = new RegionCounts<>(recipes, byId, goals, stock, Set.of(), "P", 7, false, false, budget)) {
                while (!counts.step()) {}
                check(stop == 0 && counts.result() == null, "Invalid local proposal at cancellation " + stop);
                checkpoints = calls.get();
            } catch (CancellationException expected) {
                check(calls.get() >= limit, "Early cancellation");
            } finally {
                check(budget.reservedBytes() == 0, "Local proposal leaked at cancellation " + stop);
            }
        }

        var catalog = new ArrayList<>(recipes);
        catalog.add(ordered("outside", Map.of("raw", 1L), Map.of("P", 7L)));
        var budget = budget();
        System.out.println("Selected deficit cancellation checkpoints=" + checkpoints);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(catalog), "P", 7, stock, false, false, budget);
        try {
            while (!work.step()) {}
            var plan = work.result();
            check(plan.status().executable() && !work.latest().status().originalInfeasible(), "Local deficit escaped to full catalog");
            PlanVerifier.verifyRuntimeInventory(plan);
        } finally { work.close(); }
        check(budget.reservedBytes() == 0, "Full catalog leaked");
    }

    private static void rowAndColumnCoverage() {
        var outputs = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 257; i++) outputs.put("key" + i, 1L);
        var recipes = List.of(recipe("many", Map.of(), outputs));
        var goals = new LinkedHashMap<String, BigInteger>();
        outputs.keySet().forEach(key -> goals.put(key, BigInteger.ONE));
        var budget = budget();
        try (var all = projected(recipes, goals, Map.of(), Set.of(), budget)) {
            check(all != null && all.constraints.size() == outputs.size() &&
                    all.rowKeys.containsAll(outputs.keySet()), "Locally produced constraint lost");
        }
        try (var allowed = projected(recipes, goals, Map.of(), Set.of("key0"), budget)) {
            check(allowed != null && allowed.constraints.size() == 256, "External output consumed a constrained-row slot");
        }
        var many = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < 193; i++) {
            var id = "make" + i;
            many.put(id, recipe(id, Map.of("feed", 1L), Map.of("goal", 1L)));
        }
        var stock = Map.of("feed", 7L);
        var goal = Map.of("goal", BigInteger.valueOf(7L));
        var queue = new AnytimeQueue(budget);
        queue.add(many);
        int turns = 0;
        try (var counts = new RegionCounts<>(List.copyOf(many.values()), many, goal, stock, Set.of(), "goal", 7, false, false, budget)) {
            boolean done;
            do {
                try (var turn = queue.select().begin()) {
                    done = counts.step();
                    turns++;
                }
            } while (!done);
            var result = counts.result();
            check(turns > 1 && result != null && result.runs().equals(BigInteger.ONE), "Interrupted count search lost");
            var plan = new GraphPlan<>("goal", 7, false, result.body(), many, stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        check(budget.reservedBytes() == 0, "Admission leaked");
    }

    private static void cancellationAndMemory() {
        var recipes = recipes(600);
        var goals = Map.of("B", BigInteger.valueOf(100));
        for (int stop = 1; stop <= 300; stop++) {
            int limit = stop;
            var calls = new AtomicInteger();
            var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> calls.incrementAndGet() >= limit, System::nanoTime);
            try (var model = projected(recipes, goals, Map.of("A", 1L), Set.of(), budget)) {
                if (model != null) check(model.constraints.size() == 2, "Bad admitted model");
            } catch (CancellationException expected) {}
            check(budget.reservedBytes() == 0, "Cancellation leaked at " + stop);
        }
        var measured = budget();
        long bytes;
        try (var model = projected(recipes, goals, Map.of("A", 1L), Set.of(), measured)) {
            check(model != null, "Missing sparse region");
            bytes = measured.reservedBytes();
        }
        check(bytes < 512L << 10 && measured.reservedBytes() == 0, "Small region materialized a fixed workspace");
        for (long memory : new long[] { 1, 1024, bytes - 1, bytes, 512L << 10 }) {
            var budget = new PlanningBudget(0, 4_000_000, memory, () -> false, System::nanoTime);
            try (var model = projected(recipes, goals, Map.of("A", 1L), Set.of(), budget)) {
                check((model != null) == (memory >= bytes), "Wrong sparse admission at " + memory);
            }
            check(budget.reservedBytes() == 0, "Memory refusal leaked");
        }
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
