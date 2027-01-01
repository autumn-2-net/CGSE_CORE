// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** FIFO discovery of every source, including the input position of a wide recipe. */
final class CountClosureCompilation<K> implements AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final K target;
    private final Set<K> additional, supplied;
    private final Set<String> excluded;
    private final PlanningBudget budget;
    private CountScopeLookup<K, GraphCompiler.CountClosure<K>> scope;
    private GraphCompiler.CountClosure<K> result;
    private List<GraphRecipe<K>> recipes;
    private Map<String, Integer> columns;
    private List<K> keys;
    private Map<K, Integer> ids;
    private Iterator<K> seeds, inputs;
    private Iterator<GraphRecipe<K>> producers;
    private int cursor;
    private long incidences, memory;
    private boolean checked, done;

    CountClosureCompilation(GraphCompiler<K> compiler, K target, Set<K> additional, Set<String> excluded,
                            PlanningBudget budget, Set<K> supplied) {
        this(compiler, target, additional, excluded, budget, supplied, null);
    }

    CountClosureCompilation(GraphCompiler<K> compiler, K target, Set<K> additional, Set<String> excluded,
                            PlanningBudget budget, Set<K> supplied, CountScopeLookup.Prefix prefix) {
        this.compiler = compiler;
        this.target = target;
        this.additional = additional;
        this.excluded = excluded;
        this.budget = budget;
        this.supplied = supplied;
        if (supplied.isEmpty() && GraphCompiler.cacheableCountCatalog(0, additional.size(), excluded.size(), 0))
            scope = new CountScopeLookup<>(compiler.countClosures, target, additional, excluded, Set.of(), budget, prefix);
    }

    boolean step() {
        if (done) return true;
        do {
            if (!checked) {
                if (scope != null) {
                    if (!scope.step()) return false;
                    result = scope.hit();
                    if (result != null) {
                        budget.note("count_closure", "reused; recipes=" + result.recipes().size() +
                                "; materials=" + result.keys().size());
                        return done = true;
                    }
                }
                checked = true;
            } else if (result != null) {
                return publish();
            } else if (keys == null) {
                // The queue is also the ordered material index for this model.
                if (!reserve(512L + 96L * (1L + additional.size()))) return done = true;
                recipes = new ArrayList<>();
                columns = new LinkedHashMap<>();
                keys = new ArrayList<>();
                ids = new LinkedHashMap<>();
                add(target);
                seeds = additional.iterator();
            } else if (seeds.hasNext()) {
                budget.compilationScan();
                var key = seeds.next();
                if (!supplied.contains(key) && !ids.containsKey(key)) add(key);
            } else if (inputs != null && inputs.hasNext()) {
                budget.compilationScan();
                var key = inputs.next();
                if (supplied.contains(key) || ids.containsKey(key)) continue;
                if (keys.size() == Integer.MAX_VALUE - 8 || !reserve(96)) return done = true;
                add(key);
            } else if (producers != null && producers.hasNext()) {
                budget.compilationCharge(1);
                var recipe = producers.next();
                if (excluded.contains(recipe.id()) || columns.containsKey(recipe.id())) continue;
                if (recipes.size() == Integer.MAX_VALUE - 8 || !reserve(96)) return done = true;
                columns.put(recipe.id(), recipes.size());
                recipes.add(recipe);
                incidences += recipe.inputs().size() + (long) recipe.outputs().size();
                inputs = recipe.inputs().keySet().iterator();
            } else if (cursor < keys.size()) {
                budget.compilationCharge(1);
                producers = compiler.producers(keys.get(cursor++)).iterator();
            } else {
                // Ownership ends here. Neither a later call nor close mutates
                // these collections. No final scan of the binding table.
                var frozen = Collections.unmodifiableList(recipes);
                result = new GraphCompiler.CountClosure<>(frozen,
                        Collections.unmodifiableList(keys), incidences, new CountBindings<>(frozen, columns),
                        Collections.unmodifiableMap(ids), supplied.size());
                return publish();
            }
        } while (!budget.yieldRequested());
        return false;
    }

    private boolean publish() {
        if (scope != null && result.weight() + excluded.size() <= CountScopeCache.MAX_WEIGHT) {
            try {
                if (!scope.prepare()) return false;
                if (!scope.declined()) scope.publish(result, result, Map.of());
            } catch (RuntimeException failure) {
                budget.failedPreparation("count_closure", failure);
            }
        }
        return done = true;
    }

    private void add(K key) {
        ids.put(key, keys.size());
        keys.add(key);
    }

    private boolean reserve(long bytes) {
        if (!budget.tryReserve(bytes)) return false;
        memory += bytes;
        return true;
    }

    GraphCompiler.CountClosure<K> result() {
        if (!done) throw new IllegalStateException("Incomplete count closure");
        return result;
    }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
        recipes = null;
        columns = null;
        keys = null;
        ids = null;
        seeds = inputs = null;
        producers = null;
        if (scope != null) scope.close();
        scope = null;
        done = true;
    }
}
