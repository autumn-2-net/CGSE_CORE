// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// StartupCountProbe-ddebbbfcc28e with self-contained inputs. The archived
// campaign runner and its external input format remain in probes/java.
package org.cgse.core;

import java.util.*;

public final class StartupCountProbe {
    private static GraphRecipe<String> recipe(String id, String input, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    public static void main(String[] args) {
        var routes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 8300; i++) routes.add(recipe("alt" + i, "missing", "mid"));
        routes.add(recipe("source", "ore", "mid"));
        routes.add(recipe("finish", "mid", "target"));
        for (int order = 0; order < 3; order++) {
            if (order != 0) Collections.shuffle(routes, new Random(order));
            var compiler = new GraphCompiler<>(routes);
            for (boolean supplied : List.of(false, true, false)) run(compiler, supplied);
        }
    }

    private static void run(GraphCompiler<String> compiler, boolean supplied) {
        var stock = supplied ? Map.<String, Long>of() : Map.of("ore", 3L);
        var external = supplied ? Set.of("ore") : Set.<String>of();
        var b = new PlanningBudget(0, 40_000_000, 128L << 20, () -> false, System::nanoTime);
        try (var full = RecipeCountModel.create(compiler, "target", 3, stock, Map.of(), external, Set.of(), true, b)) {
            if (full == null || full.recipes.size() != compiler.catalog().size() || !full.keys.contains("ore"))
                throw new AssertionError("Full count closure dropped a source");
        }
        Set<String> dead;
        try (var check = new MissingStockAnalysis<>(compiler, "target", stock, external, Set.of(), Set.of(), true, b)) {
            while (!check.step()) {}
            dead = check.unreachableRecipes();
            if (check.blocked() || dead.size() != compiler.catalog().size() - 2)
                throw new AssertionError("Wrong startup reachability");
        }
        var kept = compiler.catalog().stream().filter(r -> !dead.contains(r.id())).toList();
        var active = new GraphCompiler<>(kept);
        var closure = active.countClosure("target", Set.of(), Set.of(), b);
        if (closure == null || closure.recipes().size() != 2 || !closure.keys().equals(List.of("target", "mid", "ore")))
            throw new AssertionError("Invalid surviving closure");
        try (var solve = new IntegerCountSearch<>(active, "target", 3, stock, Map.of(), external,
                Set.of(), true, true, b, System.nanoTime())) {
            while (!solve.step(null)) {}
            var answer = solve.result();
            if (answer == null || !answer.status().executable()
                    || !answer.patternTimes().equals(Map.of("source", 3L, "finish", 3L)))
                throw new AssertionError("Lost reachable production");
            PlanVerifier.verify(answer);
            PlanVerifier.verifyRuntimeInventory(answer);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Startup search retained memory");
    }
}
