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
    private Map<K, Long> stock, seeds;
    private Set<K> external;
    private Iterator<K> inventory, requestedGoals, supply;
    private int nextGoal;
    private boolean sameOrder;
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

    enum Agreement { PENDING, DECLINED, PERMUTED, EXACT }

    /** Admission owns the original order's frozen views. Normally the
     * destination shares all three. A copied view must match in full before
     * proof exchange, including values wider than a single transfer. */
    Agreement request(K target, Map<K, Long> priorStock, Map<K, Long> priorGoals, Set<K> priorExternal,
                      Map<K, Long> stock, Map<K, Long> goals, Set<K> external) {
        try {
            if (inventory == null) {
                budget.cacheScan();
                if (priorStock.size() != stock.size() || priorGoals.size() != goals.size() ||
                        priorExternal.size() != external.size()) return Agreement.DECLINED;
                if (priorStock == stock && priorGoals == goals && priorExternal == external)
                    return ordered ? Agreement.EXACT : Agreement.PERMUTED;
                // Only iterators and references are retained; the inventories
                // and goal ordering already belong to the two request scopes.
                long bytes = 256L;
                if (!budget.tryReserveSpare(bytes)) return Agreement.DECLINED;
                memory = bytes;
                this.stock = stock;
                this.seeds = goals;
                this.external = external;
                inventory = priorStock == stock ? Collections.emptyIterator() : priorStock.keySet().iterator();
                requestedGoals = priorGoals == goals ? Collections.emptyIterator() : goals.keySet().iterator();
                supply = priorExternal == external ? Collections.emptyIterator() : external.iterator();
                sameOrder = ordered;
                nextGoal = 1; // The target precedes all additional goals.
            } else if (this.stock != stock || seeds != goals || this.external != external) {
                // A different destination cannot inherit a checked prefix.
                return Agreement.DECLINED;
            }
            while (!budget.yieldRequested()) {
                if (inventory.hasNext()) {
                    if (!PlanningInventory.matchesBatch(priorStock, stock, inventory, budget)) return Agreement.DECLINED;
                } else if (requestedGoals.hasNext()) {
                    budget.cacheScan();
                    var key = requestedGoals.next();
                    if (!PlanningInventory.matchesEntry(goals, priorGoals, key)) return Agreement.DECLINED;
                    if (sameOrder && !target.equals(key)) sameOrder = key.equals(model.keys.get(nextGoal++));
                } else if (supply.hasNext()) {
                    budget.cacheScan();
                    if (!priorExternal.contains(supply.next())) return Agreement.DECLINED;
                } else {
                    budget.checkpoint();
                    return sameOrder ? Agreement.EXACT : Agreement.PERMUTED;
                }
            }
            return Agreement.PENDING;
        } catch (RuntimeException failure) {
            budget.failedLookup("count_transfer", failure);
            return Agreement.DECLINED;
        }
    }

    private boolean finish(boolean matched) {
        accepted = matched;
        done = true;
        releaseCheck();
        return true;
    }

    @Override public void close() {
        done = true;
        accepted = false;
        releaseCheck();
    }

    private void releaseCheck() {
        startup = verification = sources = local = null;
        visited = null;
        inventory = requestedGoals = supply = null;
        stock = seeds = null;
        external = null;
        budget.release(memory);
        memory = 0;
    }
}
