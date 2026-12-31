// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Immutable all-source closure in catalog recipe/material coordinates. Only
 * incidence and exact coefficients are retained; inventory, goals and branch
 * assumptions are overlays owned by the current request. The external supply
 * projection is part of the cache key, never inferred from current stock.
 * This must never be replaced by a selected-source compilation.
 */
final class CountCatalog<K> {

    final List<GraphRecipe<K>> recipes;
    final List<K> keys;
    final Map<K, Integer> ids;
    private final List<Map<Integer, BigInteger>> terms;
    record Source<K>(K material, Source<K> next) {}
    final Map<Integer, Source<K>> external;
    private final int suppliedCount;
    final long incidences;
    private final Map<GraphRecipe<K>, Integer> columns;
    private final GraphCompiler.CountClosure<K> closure;

    static <K> CountCatalog<K> snapshot(RecipeCountModel<K> model, long entries, PlanningBudget budget) {
        try (var copy = new Publication<>(model, entries, budget)) {
            while (!copy.step()) { /* Direct users drain the same writer. */ }
            return copy.result();
        }
    }

    /** The write quota and live workspace both apply to an interrupted
     * publication. Nothing is reachable from the compiler before completion. */
    static final class Publication<K> implements AutoCloseable {
        private final RecipeCountModel<K> model;
        private final PlanningBudget budget;
        private final long entries;
        private final Map<Integer, Source<K>> external = new HashMap<>();
        private final List<Map<Integer, BigInteger>> rows = new ArrayList<>();
        private final Map<GraphRecipe<K>, Integer> positions = new IdentityHashMap<>();
        private Iterator<K> supplied;
        private int row, column;
        private long memory;
        private CountCatalog<K> result;
        private boolean done;

        Publication(RecipeCountModel<K> model, long entries, PlanningBudget budget) {
            this.model = model;
            this.budget = budget;
            this.entries = entries;
        }

        boolean step() {
            if (done) return true;
            if (supplied == null) {
                budget.checkpoint();
                long scans = 2L * model.recipes.size() + 3L * model.keys.size() +
                        model.rowKeys.size() + model.external.size();
                long bytes = 256L + 64L * model.recipes.size() + 16L * model.keys.size() + 96L * model.external.size();
                if (scans > budget.remainingCachePreparationTicks() / PlanningBudget.Operation.SCAN.ticks ||
                        !budget.tryReserveSpare(bytes)) return done = true;
                memory = bytes;
                supplied = model.external.iterator();
            }
            do {
                if (supplied.hasNext()) {
                    if (!budget.tryCacheScan(1)) return done = true;
                    // The source is a set. Its members are already unique.
                    // Keep collisions explicit for a pausable lookup.
                    var key = supplied.next();
                    int hash = key.hashCode();
                    external.put(hash, new Source<>(key, external.get(hash)));
                } else if (rows.size() < model.keys.size()) {
                    // Material rows keep the exact key objects and relative
                    // order of the closure. A supplied key omits its balance.
                    // Merge the two sequences without a second id lookup.
                    boolean present = row < model.rowKeys.size() &&
                            model.rowKeys.get(row) == model.keys.get(rows.size());
                    if (!budget.tryCacheScan(present ? 4 : 3)) return done = true;
                    rows.add(present ? model.constraints.get(row++).terms() : null);
                } else if (row != model.rowKeys.size()) {
                    // A reordered or foreign row cannot be a cache donor.
                    return done = true;
                } else if (column < model.recipes.size()) {
                    if (!budget.tryCacheScan(2)) return done = true;
                    positions.put(model.recipes.get(column), column);
                    column++;
                } else {
                    result = new CountCatalog<>(this);
                    return done = true;
                }
            } while (!budget.yieldRequested());
            return false;
        }

        CountCatalog<K> result() { return result; }

        @Override public void close() {
            budget.release(memory);
            memory = 0;
            done = true;
        }
    }

    private CountCatalog(Publication<K> copy) {
        closure = copy.model.closure;
        recipes = closure.recipes();
        keys = closure.keys();
        ids = copy.model.ids;
        external = Collections.unmodifiableMap(copy.external);
        suppliedCount = copy.model.external.size();
        // Even an empty material row needs the same current RHS on a
        // cold request. Borrowing it costs no more than rebuilding it.
        terms = Collections.unmodifiableList(copy.rows);
        incidences = copy.entries;
        columns = Collections.unmodifiableMap(copy.positions);
    }

    long weight() {
        return incidences + recipes.size() + keys.size() + suppliedCount;
    }

    /** Null denotes a supplied key. An empty coefficient map still has a
     * real balance and must receive the current order's RHS. */
    Map<Integer, BigInteger> terms(int key) { return terms.get(key); }

    GraphCompiler.CountClosure<K> closure() {
        return closure;
    }

    /**
     * Match immutable recipe identities, then translate donor coefficients to
     * the current coordinates and patch added/removed recipes. Only materials
     * whose complete old row is present can use this path; other rows are built
     * from all current recipes. Stable rows retain their coefficient analysis.
     * No RHS, domain, source-completeness claim or proof crosses requests.
     */
    Map<K, Map<Integer, BigInteger>> unchangedRows(List<GraphRecipe<K>> current, List<K> currentKeys,
                                                Set<K> supplied, PlanningBudget budget) {
        try (var work = new CountCatalogTranslation<>(this, current, currentKeys, supplied, budget, null)) {
            while (!work.step()) { /* Direct users drain the same remapping. */ }
            return work.result();
        }
    }

    Integer column(GraphRecipe<K> recipe) { return columns.get(recipe); }
    boolean uniqueColumns() { return columns.size() == recipes.size(); }
}
