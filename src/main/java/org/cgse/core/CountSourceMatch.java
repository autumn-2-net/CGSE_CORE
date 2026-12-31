// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Check a scout's immutable backward closure against the destination's
 * existing producer index. No new goal expansion or row construction. */
final class CountSourceMatch<K> implements AutoCloseable {
    private final RecipeCountModel<K> model;
    private final GraphCompiler<K> origin, destination;
    private final Set<String> excluded;
    private final boolean preserve;
    private final PlanningBudget budget;
    private Iterator<GraphRecipe<K>> startup, verification, sources, local;
    private int[] visited;
    private int key, count;
    private long memory;
    private boolean done, accepted, ordered = true, refused;

    CountSourceMatch(RecipeCountModel<K> model, GraphCompiler<K> origin, GraphCompiler<K> destination, Set<String> excluded,
                     boolean preserve, PlanningBudget budget) {
        this.model = model;
        this.origin = origin;
        this.destination = destination;
        this.excluded = Set.copyOf(excluded);
        this.preserve = preserve;
        this.budget = budget;
    }

    boolean applies(GraphCompiler<K> compiler, Set<String> exclusions) {
        return destination == compiler && excluded.equals(exclusions);
    }

    boolean accepted() { return accepted; }
    boolean ordered() { return accepted && ordered; }
    boolean refused() { return refused; }

    boolean step() {
        if (done) return true;
        try {
            do {
                budget.cacheScan();
                if (visited == null) {
                    if (model.sourceCatalog == null || model.closure == null || model.graphMode != destination.mode())
                        return finish(false);
                    // Even an unused producer can make a consumed seed recoverable.
                    if (preserve && model.graphMode == GraphMode.FULL) {
                        if (!model.verificationExcluded.equals(excluded)) return finish(false);
                        var all = destination.verificationCatalog();
                        if (model.verificationRecipes != all) {
                            if (model.verificationRecipes == null || model.verificationRecipes.size() != all.size())
                                return finish(false);
                            startup = model.verificationRecipes.iterator();
                            verification = all.iterator();
                        }
                    }
                    long bytes = 256L + 4L * model.recipes.size();
                    if (!budget.tryReserveSpare(bytes)) {
                        refused = true;
                        return finish(false);
                    }
                    memory = bytes;
                    visited = new int[model.recipes.size()];
                } else if (startup != null && startup.hasNext()) {
                    if (startup.next() != verification.next()) return finish(false);
                } else if (sources != null && sources.hasNext()) {
                    var recipe = sources.next();
                    if (excluded.contains(recipe.id())) continue;
                    var column = model.closure.bindings().columns.get(recipe.id());
                    if (column == null || model.recipes.get(column) != recipe) return finish(false);
                    if (visited[column] == 0) {
                        ordered &= count == column;
                        count++;
                    }
                    visited[column] = key;
                } else if (local != null && local.hasNext()) {
                    // A custom preference index can omit a co-product edge
                    // even when this recipe still occurs at another key.
                    var recipe = local.next();
                    if (model.verificationExcluded.contains(recipe.id())) continue;
                    var column = model.closure.bindings().columns.get(recipe.id());
                    if (column == null || visited[column] != key) return finish(false);
                } else if (key < model.keys.size()) {
                    var material = model.keys.get(key++);
                    sources = destination.producers(material).iterator();
                    local = origin.producers(material).iterator();
                } else {
                    // Every local edge must still occur and every producer
                    // at a local key must be local. Starting at the same goals,
                    // induction on their immutable input edges gives both
                    // inclusions. First occurrence fixes column order, even
                    // for recipes encountered at several co-product keys.
                    return finish(count == model.recipes.size());
                }
            } while (!budget.yieldRequested());
            return false;
        } catch (RuntimeException failure) {
            budget.failedLookup("count_transfer", failure);
            return finish(false);
        }
    }

    private boolean finish(boolean matched) {
        accepted = matched;
        close();
        return true;
    }

    @Override public void close() {
        done = true;
        startup = verification = sources = local = null;
        visited = null;
        budget.release(memory);
        memory = 0;
    }
}
