// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Physical providers, startup returns and selected priority are three different scopes. */
public final class CatalogSupplierOrderTest {
    private static GraphRecipe<String> row(String id, long amount, boolean reusable) {
        var input = new GraphRecipe.Slot<>("token", 2, 0, reusable, reusable);
        return new GraphRecipe<>(id, id, List.of(input), Map.of("token", amount, id, 1L));
    }

    private static void check(GraphCompiler<String> compiler, List<GraphRecipe<String>> recipes) {
        var canonical = (GraphRecipeCatalog<String>) compiler.verificationCatalog();
        var expectedPhysical = recipes.stream().filter(r -> r.executionOutputs().containsKey("token")).toList();
        if (!expectedPhysical.equals(canonical.producerIndex().get("token"))) throw new AssertionError("physical rows");
        var from = canonical.logicalSuppliers("token");
        for (var recipe : recipes)
            if (!from.hasNext() || from.next() != recipe) throw new AssertionError("lost or out of order " + recipe.id());
        if (from.hasNext() || canonical.logicalSuppliers("missing").hasNext()) throw new AssertionError("extra return");
        try {
            canonical.producerIndex().get("token").clear();
            throw new AssertionError("mutable provider row");
        } catch (UnsupportedOperationException expected) {}
    }

    public static void main(String[] args) {
        var recipes = new ArrayList<>(List.of(row("first", 2, true), row("unchanged", 2, false),
                row("extra", 3, true), row("middle", 2, true), row("loss", 1, false), row("last", 2, true)));
        for (int order = 0; order < 32; order++) {
            if (order > 0) Collections.shuffle(recipes, new Random(order));
            var direct = new GraphCompiler<>(recipes, Map.of());
            if (!direct.producers("token").isEmpty()) throw new AssertionError("priority was broadened");
            check(direct, recipes);
            var sliced = new CatalogIndex<>(recipes);
            var b = new PlanningBudget(0, 1000, () -> false);
            while (!sliced.step(b)) {}
            check(sliced.result(), recipes);
            if (!sliced.step(b) || b.searchWork() != 0 || b.compilationWork() <= 0) throw new AssertionError("ledger");
        }
        System.out.println("Canonical logical and physical provider order verified");
    }
}
