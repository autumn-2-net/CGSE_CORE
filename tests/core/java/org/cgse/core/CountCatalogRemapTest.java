// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Compare every reused row with a freshly built complete material equation. */
public final class CountCatalogRemapTest {
    public static void main(String[] args) {
        var original = recipes();
        var random = new Random(2026101402L);
        var donorBudget = budget();
        CountCatalog<String> donor;
        try (var model = model(original, Set.of(), Set.of(), "target0", 1, donorBudget)) {
            long incidences = model.recipes.stream().mapToLong(r -> r.inputs().size() + r.outputs().size()).sum();
            var disabled = new PlanningBudget(0, 2048, 2048, 0, 64L << 20, () -> false, System::nanoTime);
            check(CountCatalog.snapshot(model, incidences, disabled) == null && disabled.searchWork() == 0,
                    "Disabled retention affected search");
            long before = donorBudget.searchWork();
            donor = CountCatalog.snapshot(model, incidences, donorBudget);
            check(donor != null && donorBudget.searchWork() == before && donorBudget.cachePreparationWork() > 0,
                    "Snapshot must use independent cache work");
        }
        check(donorBudget.reservedBytes() == 0, "Donor retained request memory");
        overlayAndMiss(original);
        replacedSources(original);
        sparseGoals();
        var tight = new PlanningBudget(0, 256, 2048, 0, 64L << 20, () -> false, System::nanoTime);
        long before = tight.serviceTicks();
        var mapped = donor.unchangedRows(donor.recipes, donor.keys, Set.of(), tight);
        check(mapped.size() == donor.keys.size() && tight.threadTicks() == 0 && tight.cachePreparationWork() == 0 &&
                tight.cacheAccessWork() > 0 && tight.serviceTicks() > before, "Borrowing immutable rows consumed order work");
        var lowMemory = new PlanningBudget(0, 256, 256, 0, 1, () -> false, System::nanoTime);
        check(donor.unchangedRows(donor.recipes, donor.keys, Set.of(), lowMemory).isEmpty() &&
                lowMemory.reservedBytes() == 0, "Remapping ignored workspace");
        var duplicate = new ArrayList<>(donor.recipes);
        duplicate.add(donor.recipes.get(0));
        check(donor.unchangedRows(duplicate, donor.keys, Set.of(), tight).isEmpty() && tight.threadTicks() == 0,
                "A duplicated column cannot borrow a single source coefficient");
        var moved = new ArrayList<>(donor.recipes);
        Collections.reverse(moved);
        var translating = budget();
        check(!donor.unchangedRows(moved, donor.keys, Set.of(), translating).isEmpty() &&
                translating.searchWork() > 0 && translating.cacheAccessWork() > 0 && translating.reservedBytes() == 0,
                "Actual coordinate translation must consume order work");
        long reused = 0;
        for (int sample = 0; sample < 240; sample++) {
            var current = new ArrayList<>(original);
            Collections.shuffle(current, random);
            if (sample % 3 == 0) {
                String id = "source" + sample % 48;
                current.removeIf(r -> r.id().equals(id));
                // Same ID, changed coefficients and a new byproduct producer.
                current.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("ore0", 17)), Map.of("m", 2L, "ore1", 3L)));
            }
            if (sample % 5 == 0) current.add(new GraphRecipe<>("new", "new", List.of(new GraphRecipe.Slot<>("ore2", 5)), Map.of("ore3", 9L)));
            if (sample % 7 == 0) current.removeIf(r -> r.id().equals("source47"));
            Set<String> excluded = sample % 4 == 0 ? Set.of("source46") : Set.of();
            Set<String> external = sample % 6 == 0 ? Set.of("ore4") : Set.of();
            var budget = budget();
            try (var cold = model(current, external, excluded, "target" + sample % 8, sample + 1, budget)) {
                var shared = donor.unchangedRows(cold.recipes, cold.keys, external, budget);
                check(shared.size() >= 20, "Dense remapped closure was not reused");
                for (var row : shared.entrySet()) {
                    int id = cold.rowKeys.indexOf(row.getKey());
                    check(id >= 0 && cold.constraints.get(id).terms().equals(row.getValue()), "Stale supply or wrong coordinate: " + sample + "/" + row.getKey());
                    check(new ArrayList<>(row.getValue().keySet()).equals(new ArrayList<>(cold.constraints.get(id).terms().keySet())), "Coefficient order changed");
                    reused++;
                }
            }
            check(budget.reservedBytes() == 0, "Remapping leaked request memory");
        }
        // Integration: alternate closures of different depths so every common
        // recipe moves. The compiler must retain the same order as a cold walk.
        var compiler = new GraphCompiler<>(original);
        for (int i = 0; i < 64; i++) {
            var a = budget(); var b = budget();
            String target = "target" + i % 8;
            Map<String, Long> stock = Map.of("ore0", 13L * i, "m", 11L);
            Set<String> excluded = i % 5 == 0 ? Set.of("source1") : Set.of();
            Set<String> external = i % 7 == 0 ? Set.of("ore7") : Set.of();
            try (var cold = RecipeCountModel.create(new GraphCompiler<>(original), target, i + 1, stock, Map.of(), external, excluded, true, a);
                 var warm = RecipeCountModel.create(compiler, target, i + 1, stock, Map.of(), external, excluded, true, b)) {
                check(cold.constraints.equals(warm.constraints) && cold.rowKeys.equals(warm.rowKeys) && cold.recipes.equals(warm.recipes), "Compiler changed the full count model");
            }
            check(a.reservedBytes() == 0 && b.reservedBytes() == 0, "Model leaked request memory");
        }
        check(compiler.cacheMetrics().caches().get("count_overlap").hits() > 0, "Compiler bypassed remap reuse");
        var stopped = budget(); stopped.cancel();
        boolean cancelled = false;
        try { donor.unchangedRows(donor.recipes, donor.keys, Set.of(), stopped); }
        catch (java.util.concurrent.CancellationException expected) { cancelled = true; }
        check(cancelled && stopped.reservedBytes() == 0, "Remapping ignored cancellation");
        System.out.println("Count catalog remapping: " + reused + " independently rebuilt rows; 240 source changes and 64 complete request overlays passed");
    }

    private static void overlayAndMiss(List<GraphRecipe<String>> source) {
        var recipes = new ArrayList<>(source);
        recipes.add(new GraphRecipe<>("last", "last", List.of(new GraphRecipe.Slot<>("isolated", 1)), Map.of("out", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        int rows = 0;
        for (int visit = 0; visit < 2; visit++) {
            try (var model = RecipeCountModel.forBounds(compiler, "target0", 1, Map.of(), Map.of(), Set.of(), Set.of(), budget())) {
                rows = model.rowKeys.size();
            }
        }
        var cold = budget();
        try (var expected = RecipeCountModel.forBounds(new GraphCompiler<>(recipes), "out", 3, Map.of(), Map.of(), Set.of(), Set.of(), cold)) {
            var miss = new PlanningBudget(0, cold.searchWork(), cold.compilationWork(), 0, 64L << 20, () -> false, System::nanoTime);
            try (var actual = RecipeCountModel.forBounds(compiler, "out", 3, Map.of(), Map.of(), Set.of(), Set.of(), miss)) {
                check(actual.constraints.equals(expected.constraints) && miss.searchWork() == cold.searchWork() &&
                        miss.compilationWork() <= cold.compilationWork() && miss.cacheAccessWork() > 0,
                        "A disjoint donor changed cold work or material rows");
            }
            check(miss.reservedBytes() == 0, "Rejected donor leaked memory");
        }
        var hit = new PlanningBudget(0, rows, 1, 0, 64L << 20, () -> false, System::nanoTime);
        var stock = Map.of("m", 13L, "ore2", 3L);
        try (var actual = RecipeCountModel.forBounds(compiler, "target0", 5, stock, Map.of(), Set.of(), Set.of(), hit);
             var expected = RecipeCountModel.forBounds(new GraphCompiler<>(recipes), "target0", 5, stock, Map.of(), Set.of(), Set.of(), budget())) {
            check(actual.constraints.equals(expected.constraints) && hit.searchWork() == rows && hit.compilationWork() == 0 &&
                    hit.cacheAccessWork() > 0 && hit.cachePreparationWork() == 0, "A hit must rebuild only the current RHS");
        }
        check(hit.reservedBytes() == 0, "Overlay leaked memory");
        System.out.println("Catalog miss cold bound=" + cold.searchWork() + ", hit RHS=" + rows + ", access=" + hit.cacheAccessWork());
    }

    private static void replacedSources(List<GraphRecipe<String>> recipes) {
        var earlier = new LinkedHashSet<String>();
        var current = new LinkedHashSet<String>();
        for (int i = 0; i < 24; i++) {
            earlier.add("source" + i);
            current.add("source" + (i + 24));
        }
        var compiler = new GraphCompiler<>(recipes);
        for (int i = 0; i < 2; i++)
            try (var ignored = RecipeCountModel.forBounds(compiler, "target0", 1, Map.of(), Map.of(), Set.of(), earlier, budget())) {}
        var cold = budget();
        try (var expected = RecipeCountModel.forBounds(new GraphCompiler<>(recipes), "target0", 1, Map.of(), Map.of(), Set.of(), current, cold)) {
            var warm = new PlanningBudget(0, cold.searchWork(), cold.compilationWork(), 0, 64L << 20, () -> false, System::nanoTime);
            try (var actual = RecipeCountModel.forBounds(compiler, "target0", 1, Map.of(), Map.of(), Set.of(), current, warm)) {
                check(actual.constraints.equals(expected.constraints) && actual.recipes.equals(expected.recipes) &&
                        warm.searchWork() <= cold.searchWork() && warm.cacheAccessWork() > 0,
                        "A shared finish step forced a costlier reconstruction of unrelated sources");
            }
            check(warm.reservedBytes() == 0, "Partial donor leaked memory");
            System.out.println("Replaced sources cold=" + cold.searchWork() + " warm=" + warm.searchWork());
        }
    }

    private static void sparseGoals() {
        var compiler = new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("out", 1L))));
        var seeds = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 24; i++) seeds.put("missing" + i, 1L);
        var stock = Map.of("missing3", 17L);
        var cold = budget();
        try (var expected = RecipeCountModel.forBounds(compiler, "out", 3, stock, seeds, Set.of(), Set.of(), cold);
             var retained = RecipeCountModel.forBounds(compiler, "out", 1, Map.of(), seeds, Set.of(), Set.of(), budget())) {
            var warm = new PlanningBudget(0, cold.searchWork(), cold.compilationWork(), 0, 64L << 20, () -> false, System::nanoTime);
            try (var actual = RecipeCountModel.forBounds(compiler, "out", 3, stock, seeds, Set.of(), Set.of(), warm)) {
                check(actual.constraints.equals(expected.constraints) && !actual.constraints.equals(retained.constraints) &&
                        warm.searchWork() <= cold.searchWork() && warm.cacheAccessWork() > 0,
                        "Goals without sources made a repeated closure costlier than the cold pass");
            }
            check(warm.reservedBytes() == 0, "Sparse closure leaked");
            System.out.println("Sparse goals cold=" + cold.searchWork() + " warm=" + warm.searchWork());
        }
    }

    private static RecipeCountModel<String> model(List<GraphRecipe<String>> recipes, Set<String> external, Set<String> excluded,
                                                    String target, int amount, PlanningBudget budget) {
        return RecipeCountModel.create(new GraphCompiler<>(recipes), target, amount, Map.of("ore0", 19L, "m", 2L), Map.of(), external, excluded, true, budget);
    }

    private static List<GraphRecipe<String>> recipes() {
        var result = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 48; i++) {
            var slots = new ArrayList<GraphRecipe.Slot<String>>();
            for (int j = 0; j < 24; j++) slots.add(new GraphRecipe.Slot<>("ore" + j, 1 + (i + j * 3) % 7));
            // Include both consumed and reusable per-push configurations.
            slots.add(new GraphRecipe.Slot<>("circuit", 1, 25, true, i % 2 == 0));
            var outputs = new LinkedHashMap<String, Long>(); outputs.put("m", 1L); outputs.put("circuit", 1L);
            result.add(new GraphRecipe<>("source" + i, "source" + i, slots, outputs));
        }
        for (int i = 0; i < 8; i++) {
            String input = "m";
            if (i % 2 != 0) {
                input = "bridge" + i;
                result.add(new GraphRecipe<>(input, input, List.of(new GraphRecipe.Slot<>("m", 2)), Map.of(input, 1L)));
            }
            result.add(new GraphRecipe<>("finish" + i, "finish" + i, List.of(new GraphRecipe.Slot<>(input, 3)), Map.of("target" + i, 1L)));
        }
        return result;
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 2000000, 64L << 20, () -> false, System::nanoTime); }
    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
