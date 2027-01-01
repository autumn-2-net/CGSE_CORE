// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Find a small executable support without dropping any alternative in the full model. */
public final class LargeSourceSelectionTest {
    public static void main(String[] args) {
        for (int order = 0; order < 8; order++) largeCatalog(order);
        selectionOrderAndCutoff();
        growingCatalog();
        boundedGrowthWave();
        System.out.println("Large source selection: eight 9,002-recipe orders, demand reopening, stable ties and interrupted scans passed");
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 350_000, 64L << 20, () -> false, System::nanoTime); }

    private static void largeCatalog(int order) {
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        recipes.add(recipe("consume", Map.of("X", 10L), Map.of("C", 1L)));
        for (int i = 0; i < 9000; i++) recipes.add(recipe("unfunded" + i, Map.of("raw" + i, 1L), Map.of("X", 10L)));
        recipes.add(recipe("funded", Map.of("ore", 1L), Map.of("X", 10L)));
        if (order > 0) Collections.shuffle(recipes, new Random(order));
        var compiler = new GraphCompiler<>(recipes);
        var stock = Map.of("ore", 1L, "X", 1L);
        var budget = budget();
        var closure = compiler.countClosure("C", Set.of(), Set.of(), budget);
        check(closure != null && closure.recipes().size() == recipes.size() && closure.keys().contains("ore"),
                "Full model omitted sources at order " + order);
        try (var ranking = GraphSourceRanking.createLocal(compiler, stock, Set.of(), "C", true, budget);
             var view = new GraphStockViewWork<>(compiler, "C", 1, stock, Set.of(), Map.of(), Set.of(), false, true,
                     CatalystPolicy.STOCK, budget, System.nanoTime(), GraphStockViewWork.Variant.COST, () -> ranking)) {
            while (!view.step()) {}
            var result = view.result();
            check(result != null && result.status().executable(), "Useful late source lost at order " + order + ": " + budget.diagnostics());
            check(result.patternTimes().keySet().equals(Set.of("consume", "funded")), "Unexpected support");
            try (var verification = new PlanVerification<>(result, budget)) {
                while (!verification.step()) {}
                try (var proof = new ForceCraftProof<>(result, verification, Map.of(), budget)) {
                    while (!proof.step()) {}
                    check(proof.proved(), "Late source failed final production validation");
                }
            }
            // A separate arithmetic check on the primitive route, independent
            // of the graph solver's aggregate feasibility flags.
            long runs = result.patternTimes().get("funded"), consumes = result.patternTimes().get("consume");
            check(runs == 1 && consumes == 1 && stock.get("ore") - runs >= 0 && stock.get("X") + 10 * runs - 10 * consumes == 1,
                    "Primitive inventory prefix does not fund the order");
            System.out.println("order=" + order + " search=" + budget.searchWork() + " compile=" + budget.compilationWork());
        }
        check(budget.reservedBytes() == 0, "Large view leaked");
    }

    // A funded amplifier keeps reducing its relaxed unit price. Its
    // consumers must see the first quantity increase, but their viability
    // does not depend on an asymptotically optimal heuristic price.
    private static void growingCatalog() {
        var consumer = recipe("target", Map.of("X", 1001L), Map.of("T", 1L));
        var gain = recipe("recycle", Map.of("X", 1000L), Map.of("X", 1001L));
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(consumer);
        for (int i = 0; i < 2048; i++)
            recipes.add(recipe("side" + i, Map.of("X", 1001L), Map.of("side" + i, 1L)));
        recipes.add(gain);
        for (int order = 0; order < 2; order++) {
            var compiler = new GraphCompiler<>(List.copyOf(recipes));
            for (long initial : new long[]{999, 1000}) {
                var b = budget();
                try (var ranking = GraphSourceRanking.createQuantitative(compiler, Map.of("X", initial),
                        Set.of(), "T", true, b)) {
                    while (!ranking.step()) {}
                    var score = GraphSourceSliceTest.score(ranking, "T", consumer, true, 1L, false);
                    check(Double.isFinite(score.cost()) == (initial >= 1000), "Incorrect growth reachability");
                }
                check(b.reservedBytes() == 0, "Growth ranking leaked");
            }
            Collections.reverse(recipes);
        }
    }

    // One funded return wakes every initially blocked producer. They
    // all share an output and must wake the final consumer just once.
    private static void boundedGrowthWave() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var last = recipe("final", Map.of("Y", 1L), Map.of("T", 1L));
        recipes.add(last);
        for (int i = 0; i < 8192; i++)
            recipes.add(recipe("feed" + i, Map.of("X", 2L), Map.of("Y", 1L)));
        recipes.add(recipe("grow", Map.of("X", 1L), Map.of("X", 2L)));
        for (int order = 0; order < 2; order++) {
            var compiler = new GraphCompiler<>(List.copyOf(recipes));
            for (long held : new long[]{1, 0}) {
                var budget = new PlanningBudget(0, 350_000, 256L << 10, () -> false, System::nanoTime);
                try (var ranking = GraphSourceRanking.createQuantitative(compiler, Map.of("X", held),
                        Set.of(), "T", true, budget)) {
                    while (!ranking.step()) {}
                    var score = GraphSourceSliceTest.score(ranking, "T", last, true, 1L, false);
                    check(Double.isFinite(score.cost()) == (held == 1), "Lost the funded wave or invented a seed");
                }
                check(budget.reservedBytes() == 0, "Wide growth wave leaked");
            }
            Collections.reverse(recipes);
        }
    }

    private static void selectionOrderAndCutoff() {
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        recipes.add(recipe("missing", Map.of("absent", 1L), Map.of("T", 1L)));
        recipes.add(recipe("good", Map.of("ore", 1L), Map.of("T", 2L)));
        recipes.add(recipe("tie", Map.of("ore", 1L), Map.of("T", 2L)));
        for (int i = 0; i < 100; i++) recipes.add(recipe("later" + i, Map.of("absent", 1L), Map.of("T", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var budget = budget();
        try (var ranking = GraphSourceRanking.createLocal(compiler, Map.of("ore", 1L), Set.of(), "T", true, budget)) {
            while (!ranking.step()) {}
            for (boolean byCost : new boolean[]{false, true}) for (boolean batch : new boolean[]{false, true}) {
                for (Set<String> excluded : List.of(Set.<String>of(), Set.of("missing"))) {
                    for (Set<String> tried : List.of(Set.<String>of(), Set.of("good"))) {
                        var selectable = recipes.stream().filter(recipe -> !excluded.contains(recipe.id())).toList();
                        try (var assignment = new GraphSourceAssignment<>(compiler, "T", 2, Map.of("ore", 1L),
                                Set.of(), Map.of(), key -> key.equals("ore"), excluded, Map.of("T", tried),
                                Map.of(), true, byCost, batch, budget)) {
                            long visits = 0;
                            while (!assignment.step(ranking)) {
                                check(assignment.result() == null, "Published a prefix before completing the source walk");
                                if (++visits == 8) budget.charge(8_192);
                            }
                            var found = selectable.get(assignment.result().getOrDefault("T", 0));
                            check(found.id().equals(tried.isEmpty() ? "good" : "tie"), "Filtered producer ordinal changed");
                        }
                    }
                }
            }
        }
        check(budget.reservedBytes() == 0, "Selection leaked");
    }

    static <K> GraphSourceIndex<K> prepareIndex(GraphCompiler<K> compiler, PlanningBudget budget) {
        try (var builder = new GraphSourceIndex.Builder<>(compiler.catalog(), budget)) {
            while (!builder.step()) {}
            if (builder.result() != null) compiler.rememberSourceIndex(builder.result());
            return builder.result();
        }
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
