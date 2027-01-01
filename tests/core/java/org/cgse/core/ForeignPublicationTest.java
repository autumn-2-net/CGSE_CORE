// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

public final class ForeignPublicationTest {
    private static GraphRecipe<String> recipe(String input) {
        return new GraphRecipe<>("r", "registry" + input,
                List.of(new GraphRecipe.Slot<>(input,1)), Map.of("T",1L));
    }
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, () -> false);
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"planner","compiler"};
        for (String test : args) check(test);
    }
    private static void check(String test) {
        var oldCatalog = new GraphCompiler<>(List.of(recipe("B")));
        var current = new GraphCompiler<>(List.of(recipe("A")));
        var view = oldCatalog.compile("T", Map.of(), Set.of(), budget());
        try {
            current.publish("T", Map.of(), Set.of(), view);
        } catch (IllegalArgumentException rejected) {
            System.out.println("Rejected old view");
            return;
        }
        var stats = current.cacheMetrics().caches().get("compiled");
        if (stats.entries() != 1) throw new AssertionError("one public key");
        switch (test) {
            case "planner" -> {
                var p = new GraphPlanner<>(current).plan("T",1,Map.of("B",1L),false,true,budget());
                System.out.println("plan=" + p.status() + " initial=" + p.initialExact() + " missing=" + p.missingExact());
                if (p.status().executable() || p.recipes().values().stream().anyMatch(r -> !r.equals(recipe("A"))))
                    throw new AssertionError("stock B cannot produce T in this catalog");
            }
            case "compiler" -> {
                var selected = current.compile("T", Map.of(), Set.of(), budget()).selected().get("T");
                System.out.println("binding=" + selected.binding() + " inputs=" + selected.inputs());
                if (!recipe("A").equals(selected)) throw new AssertionError("a foreign compiler supplied the recipe");
            }
            default -> throw new IllegalArgumentException(test);
        }
        var warm = current.compile("T", Map.of(), Set.of(), budget());
        var replaced = current.cacheMetrics().caches().get("compiled");
        if (replaced.entries() != 1 || replaced.weight() != stats.weight() ||
                current.cached("T", Map.of(), Set.of()) != warm)
            throw new AssertionError("replacement drift: " + replaced);
    }
}
