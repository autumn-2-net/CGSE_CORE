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
    final List<Map<Integer, BigInteger>> terms;
    final Set<K> external;
    final long incidences;
    final boolean borrowRows;
    private final Map<GraphRecipe<K>, Integer> columns;
    private final GraphCompiler.CountClosure<K> closure;

    static <K> CountCatalog<K> snapshot(RecipeCountModel<K> model, long entries, PlanningBudget budget) {
        // Optional publication draws from the preparation quota. A later
        // request can still read this snapshot with preparation disabled.
        long scans = 2L * model.recipes.size() + 3L * model.keys.size() +
                model.rowKeys.size() + model.external.size();
        if (scans > Integer.MAX_VALUE || !budget.tryCacheScan((int) scans)) return null;
        return new CountCatalog<>(model, entries, budget);
    }

    private CountCatalog(RecipeCountModel<K> model, long entries, PlanningBudget budget) {
        closure = model.closure;
        recipes = closure.recipes();
        keys = closure.keys();
        ids = model.ids;
        external = Set.copyOf(model.external);
        var rows = new ArrayList<Map<Integer, BigInteger>>(Collections.nCopies(keys.size(), Map.of()));
        // Borrow only the immutable material coefficients already built by
        // the first request. Never retain its RHS, production obligation or
        // mutable constraint list, and do not rebuild a second cold matrix.
        long coefficients = 0;
        for (int i = 0; i < model.rowKeys.size(); i++) {
            budget.checkpoint();
            var row = model.constraints.get(i).terms();
            rows.set(ids.get(model.rowKeys.get(i)), row);
            coefficients += row.size();
        }
        // A cold pass visits at least each nonzero term. Independent goals
        // can outnumber them, in which case only lend the closure on a hit.
        borrowRows = coefficients >= model.rowKeys.size();
        terms = List.copyOf(rows);
        incidences = entries;
        var positions = new IdentityHashMap<GraphRecipe<K>, Integer>();
        for (int i = 0; i < recipes.size(); i++) {
            budget.checkpoint();
            positions.put(recipes.get(i), i);
        }
        columns = Collections.unmodifiableMap(positions);
    }

    long weight() {
        return incidences + recipes.size() + keys.size() + external.size();
    }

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
        return unchangedRows(current, currentKeys, supplied, budget, null);
    }

    Map<K, Map<Integer, BigInteger>> unchangedRows(List<GraphRecipe<K>> current, List<K> currentKeys,
                                                 Set<K> supplied, PlanningBudget budget, GraphCatalogIndex<K> index) {
        budget.cacheScan();
        if (current.isEmpty() || recipes.isEmpty() || columns.size() != recipes.size() ||
                incidences <= currentKeys.size()) return Map.of();
        // The request already owns storage for its final rows. Do not evict
        // any continuation to make room for the temporary translation.
        long scratch = 256L + 4L * recipes.size() + 24L * current.size() + 80L * keys.size();
        if (!budget.tryReserveSpare(scratch)) return Map.of();
        try {
            Overlap<K> overlap;
            try {
                overlap = match(current, currentKeys, supplied, budget, index);
            } catch (RuntimeException failure) {
                budget.failedLookup("count_overlap", failure);
                return Map.of();
            }
            return overlap == null ? Map.of() : translateRows(current, currentKeys, supplied, budget, overlap);
        } finally {
            budget.release(scratch);
        }
    }

    private record Overlap<K>(int[] mapped, List<Integer> added, Set<K> changed, boolean moved) {}

    private Overlap<K> match(List<GraphRecipe<K>> current, List<K> currentKeys, Set<K> supplied,
                             PlanningBudget budget, GraphCatalogIndex<K> index) {
        // Matching immutable identities is a sparse scan. A repeated identity
        // has no one-to-one translation and must use cold construction.
        // Encode a matched column as its index plus one. The zeroed
        // array already marks every unmatched donor column.
        int[] mapped = new int[recipes.size()];
        var added = new ArrayList<Integer>();
        int unchanged = 0;
        boolean moved = false;
        long cold = 0, addedPorts = 0;
        for (int i = 0; i < current.size(); i++) {
            budget.cacheScan();
            var recipe = current.get(i);
            var ports = index == null ? null : index.ports(recipe);
            cold += ports == null ? Math.max(recipe.inputs().size(), recipe.outputs().size()) : ports.changed().length;
            Integer old = columns.get(recipe);
            if (old == null) {
                added.add(i);
                addedPorts += recipe.inputs().size() + (long) recipe.outputs().size();
            } else {
                if (mapped[old] != 0) return null;
                mapped[old] = i + 1;
                unchanged++;
                moved |= old != i;
            }
        }
        if (unchanged == 0 || addedPorts + currentKeys.size() >= cold) return null;
        Set<K> changed = new HashSet<>();
        for (int i = 0; i < recipes.size(); i++) {
            budget.cacheScan();
            if (mapped[i] == 0) changedKeys(recipes.get(i), changed, budget);
        }
        for (int column : added) changedKeys(current.get(column), changed, budget);
        long copied = 0, translated = 0, rebuilt = 0;
        for (K key : currentKeys) {
            budget.cacheScan();
            if (supplied.contains(key)) continue;
            Integer id = ids.get(key);
            if (id == null || external.contains(key)) { rebuilt++; continue; }
            if (moved || changed.contains(key)) {
                translated++;
                copied += terms.get(id).size();
            }
        }
        // Compare actual operation prices before computing any coefficient.
        // A cold visit pays once per distinct port (or indexed change). Bound
        // patches from above, including removed terms, mandatory RHS overlays
        // and both port probes for every row missing from the donor.
        long rectangle = rebuilt * current.size();
        long checks = addedPorts + currentKeys.size() + translated + rectangle;
        long scans = copied + addedPorts + 2 * rectangle;
        if (checks >= cold || scans * PlanningBudget.Operation.SCAN.ticks >=
                (cold - checks) * PlanningBudget.WORK_SCALE) return null;
        return new Overlap<>(mapped, added, changed, moved);
    }

    private void changedKeys(GraphRecipe<K> recipe, Set<K> changed, PlanningBudget budget) {
        for (var ports : List.of(recipe.inputs(), recipe.outputs())) for (K key : ports.keySet()) {
            budget.cacheScan();
            if (ids.containsKey(key)) changed.add(key);
        }
    }

    private Map<K, Map<Integer, BigInteger>> translateRows(List<GraphRecipe<K>> current, List<K> currentKeys,
                                                         Set<K> supplied, PlanningBudget budget, Overlap<K> overlap) {
        // Analyze only newly participating recipes. A new producer's exact
        // contribution joins the same material row; it cannot hide behind an
        // old row signature or a stale source-completeness claim.
        var additions = new HashMap<K, Map<Integer, BigInteger>>();
        for (int column : overlap.added) {
            var recipe = current.get(column);
            Set<K> used = new LinkedHashSet<>(recipe.inputs().keySet());
            used.addAll(recipe.outputs().keySet());
            for (K key : used) {
                budget.check();
                if (supplied.contains(key) || external.contains(key) || !ids.containsKey(key)) continue;
                var value = RecipeCountModel.coefficient(recipe, key);
                if (value.signum() != 0) additions.computeIfAbsent(key, ignored -> new LinkedHashMap<>()).put(column, value);
            }
        }
        var shared = new LinkedHashMap<K, Map<Integer, BigInteger>>();
        for (K key : currentKeys) {
            budget.cacheScan();
            if (supplied.contains(key) || external.contains(key)) continue;
            Integer id = ids.get(key);
            if (id == null) continue;
            var original = terms.get(id);
            if (!overlap.moved && !overlap.changed.contains(key)) shared.put(key, original);
            else {
                // Changing coordinates or coefficients constructs a current
                // material row. Only the lookup above is cache service.
                budget.check();
                var row = new ExactLinearProgram.RowBuilder();
                for (var term : original.entrySet()) {
                    // Coordinate lookup/reference copy, not another exact
                    // material-delta calculation. Use the existing scan cost.
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    int next = overlap.mapped[term.getKey()] - 1;
                    if (next >= 0) row.add(next, term.getValue());
                }
                var extra = additions.get(key);
                if (extra != null) for (var term : extra.entrySet()) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    row.add(term.getKey(), term.getValue());
                }
                var translated = row.build(BigInteger.ZERO).terms();
                shared.put(key, translated.equals(original) ? original : translated);
            }
        }
        return shared;
    }
}
