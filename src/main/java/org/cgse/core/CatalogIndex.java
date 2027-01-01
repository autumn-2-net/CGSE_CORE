// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Resumable producer indexing, including immutable publication of large catalogs. */
public final class CatalogIndex<K> {

    private final List<GraphRecipe<K>> catalog;
    private final Map<K, List<GraphRecipe<K>>> producers = new LinkedHashMap<>();
    private Set<String> ids = new HashSet<>();
    private Map<K, List<GraphRecipeCatalog.Read<K>>> reads;
    private int cursor;
    private final GraphMode mode;
    private final GraphCompiler.Lifetime lifetime;
    private final List<GraphRecipe<K>> verification;
    private Iterator<K> outputs;
    private Iterator<Map.Entry<K, List<GraphRecipe<K>>>> freezing;
    private GraphCompiler<K> result;

    public CatalogIndex(List<GraphRecipe<K>> catalog) {
        this(catalog, GraphMode.FULL, null, GraphCompiler.Lifetime.CATALOG);
    }

    static <K> CatalogIndex<K> projection(List<GraphRecipe<K>> recipes) {
        return new CatalogIndex<>(recipes, GraphMode.FULL, null);
    }

    CatalogIndex(List<GraphRecipe<K>> catalog, GraphCompiler<K> parent) {
        this(catalog, parent == null ? GraphMode.FULL : parent.mode(),
                parent == null ? null : parent.verificationCatalog());
    }

    CatalogIndex(List<GraphRecipe<K>> catalog, GraphMode mode, List<GraphRecipe<K>> verification) {
        this(catalog, mode, verification, GraphCompiler.Lifetime.ORDER);
    }

    private CatalogIndex(List<GraphRecipe<K>> catalog, GraphMode mode, List<GraphRecipe<K>> verification,
                         GraphCompiler.Lifetime lifetime) {
        this.lifetime = lifetime;
        this.catalog = FrozenRecipes.freeze(catalog);
        this.mode = mode;
        this.verification = verification;
    }

    /** Incremental reservation for a request-owned index, before admitting a
     * new recipe. Continuations and freezing reuse that recipe's allowance. */
    long nextBytes() {
        return outputs != null || cursor == catalog.size() ? 0 :
                128L + 160L * catalog.get(cursor).outputs().size();
    }

    public boolean step(PlanningBudget budget) {
        if (result != null) { budget.checkCancellation(); return true; }
        var frozen = advance(budget);
        if (frozen == null) return false;
        result = new GraphCompiler<>(frozen, frozen.producerIndex(), mode, verification, lifetime);
        return true;
    }

    /** Explicitly building an immutable compiler without an order uses the
     * same membership, duplicate and ordering rules as the sliced path. */
    static <K> GraphRecipeCatalog<K> direct(List<GraphRecipe<K>> catalog) {
        var builder = new CatalogIndex<>(catalog);
        GraphRecipeCatalog<K> result;
        while ((result = builder.advance(null)) == null) {}
        return result;
    }

    private GraphRecipeCatalog<K> advance(PlanningBudget budget) {
        if (cursor < catalog.size()) {
            if (budget != null) budget.compilationCharge(1);
            GraphRecipe<K> recipe = catalog.get(cursor);
            if (outputs == null) {
                if (!ids.add(recipe.id())) throw new IllegalArgumentException("Duplicate recipe ID: " + recipe.id());
                outputs = recipe.outputs().keySet().iterator();
            }
            for (int i = 0; i < 32 && outputs.hasNext(); i++) {
                K key = outputs.next();
                if (!recipe.reusableInputs().isEmpty() && !recipe.executionOutputs().containsKey(key)) {
                    // A sealed read belongs to logical returns in the
                    // original order. It can never supply a physical item.
                    if (reads == null) reads = new HashMap<>();
                    reads.computeIfAbsent(key, ignored -> new ArrayList<>(1)).add(
                            new GraphRecipeCatalog.Read<>(producers.getOrDefault(key, List.of()).size(), recipe));
                } else {
                    producers.computeIfAbsent(key, ignored -> new ArrayList<>(1)).add(recipe);
                }
            }
            if (!outputs.hasNext()) {
                cursor++;
                outputs = null;
            }
        } else {
            if (freezing == null) freezing = producers.entrySet().iterator();
            if (freezing.hasNext()) {
                if (budget != null) budget.compilationCharge(1);
                var entry = freezing.next();
                var row = entry.getValue();
                entry.setValue(row.size() == 1 ? List.of(row.get(0)) : Collections.unmodifiableList(row));
            } else {
                if (budget != null) budget.checkpoint();
                ids = null;
                freezing = null;
                return new GraphRecipeCatalog<>(catalog, producers, reads);
            }
        }
        return null;
    }

    public GraphCompiler<K> result() {
        if (result == null) throw new IllegalStateException("Catalog index incomplete");
        return result;
    }
}
