// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Single-owner all-source model preparation. A partially assembled balance
 * or production obligation can never be used as a proof domain. */
final class CountModelCompilation<K> implements RecipeCountModel.Preparation<K> {
    private enum Stage { LOOKUP, DISCOVER, ADMIT, GOALS, INDEX, DONOR, TRANSLATE, MATERIALS, PRODUCTION, PUBLISH, DONE }

    private final GraphCompiler<K> compiler;
    private final K target;
    private final long amount;
    private final Map<K, Long> stock, seeds;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean force, terminal;
    private final PlanningBudget budget;
    private final boolean cacheable;
    private Scope scope;
    private CountCatalog.Publication<K> publication;
    private Stage stage = Stage.LOOKUP;
    private CountCatalog<K> cached;
    private CountClosureCompilation<K> discovery;
    private GraphCompiler.CountClosure<K> closure;
    private RecipeCountModel<K> model;
    private Iterator<K> goals;
    private GraphCatalogIndex<K> index;
    private CountCatalogTranslation<K> translation;
    private CountMaterialRows<K> rows;
    private RecipeCountModel<K>.Production production;

    CountModelCompilation(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Map<K, Long> seeds,
                          Set<K> external, Set<String> excluded, boolean force, boolean terminal, PlanningBudget budget) {
        this.compiler = compiler;
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.seeds = seeds;
        this.external = external;
        this.excluded = excluded;
        this.force = force;
        this.terminal = terminal;
        this.budget = budget;
        cacheable = !terminal && GraphCompiler.cacheableCountCatalog(0, seeds.size(), excluded.size(), external.size());
    }

    @Override public boolean step() {
        if (stage == Stage.DONE) return true;
        budget.checkpoint();
        do {
            switch (stage) {
                case LOOKUP -> lookup();
                case DISCOVER -> {
                    if (!discovery.step()) return false;
                    closure = discovery.result();
                    discovery.close();
                    discovery = null;
                    stage = closure == null ? Stage.DONE : Stage.ADMIT;
                }
                case ADMIT -> {
                    model = RecipeCountModel.admit(compiler, closure, target, amount, stock, seeds, external,
                            excluded, force, terminal, budget);
                    if (model == null) stage = Stage.DONE;
                    else {
                        goals = seeds.keySet().iterator();
                        stage = Stage.GOALS;
                    }
                }
                case GOALS -> {
                    if (goals.hasNext()) {
                        // Keep the user's encounter order, including a seed
                        // that also names the requested output. This scan is
                        // part of its material balance, not cache service.
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        K key = goals.next();
                        model.goals.put(key, PlanningInventory.exactAmount(seeds, key));
                    } else {
                        model.goals.merge(target, BigInteger.valueOf(amount), BigInteger::add);
                        goals = null;
                        stage = cached == null ? Stage.INDEX : Stage.MATERIALS;
                    }
                }
                case INDEX -> {
                    budget.cacheScan();
                    index = compiler.catalogIndex();
                    stage = !terminal && compiler.reuseCountCatalogs() ? Stage.DONOR : Stage.MATERIALS;
                }
                case DONOR -> {
                    budget.cacheScan();
                    var donor = compiler.countRowDonor();
                    if (donor == null) stage = Stage.MATERIALS;
                    else {
                        translation = new CountCatalogTranslation<>(donor, model.recipes, model.keys, external, budget, index);
                        stage = Stage.TRANSLATE;
                    }
                }
                case TRANSLATE -> {
                    if (!translation.step()) return false;
                    var shared = translation.result();
                    compiler.countOverlap(!shared.isEmpty());
                    translation.close();
                    translation = null;
                    rows = new CountMaterialRows<>(model, null, index, shared, seeds.keySet());
                    stage = Stage.MATERIALS;
                }
                case MATERIALS -> {
                    if (rows == null) rows = new CountMaterialRows<>(model, cached, index, Map.of(), seeds.keySet());
                    if (!rows.step()) return false;
                    rows = null;
                    stage = force ? Stage.PRODUCTION : Stage.PUBLISH;
                }
                case PRODUCTION -> {
                    if (production == null) production = model.new Production(target, amount);
                    if (!production.step()) return false;
                    production = null;
                    stage = Stage.PUBLISH;
                }
                case PUBLISH -> {
                    if (!publish()) return false;
                    closePublication();
                    stage = Stage.DONE;
                }
                case DONE -> { return true; }
            }
        } while (!budget.yieldRequested());
        return stage == Stage.DONE;
    }

    /** Capture seed order and membership incrementally. Read and write
     * charge separate accounts and neither may consume an order tick. */
    private final class Scope implements AutoCloseable {
        final Set<K> required = new LinkedHashSet<>(), supplied = new HashSet<>();
        final Set<String> omitted = new HashSet<>();
        private final Iterator<K> seedKeys = seeds.keySet().iterator(), supply = external.iterator();
        private final Iterator<String> exclusions = excluded.iterator();
        private long memory;
        private boolean ready;

        boolean step(boolean write) {
            if (ready) return true;
            if (memory == 0) {
                budget.checkpoint();
                int size = 1 + seeds.size() + excluded.size() + external.size();
                long bytes = 64L * size;
                if (write && size > budget.remainingCachePreparationTicks() / PlanningBudget.Operation.SCAN.ticks) return true;
                if (!budget.tryReserveSpare(bytes)) return true;
                memory = bytes;
            }
            do {
                if (write) {
                    if (!budget.tryCacheScan(1)) return true;
                } else budget.cacheScan();
                if (seedKeys.hasNext()) required.add(Objects.requireNonNull(seedKeys.next()));
                else if (exclusions.hasNext()) omitted.add(Objects.requireNonNull(exclusions.next()));
                else if (supply.hasNext()) supplied.add(Objects.requireNonNull(supply.next()));
                else return ready = true;
            } while (!budget.yieldRequested());
            return false;
        }

        @Override public void close() { budget.release(memory); memory = 0; }
    }

    private void lookup() {
        if (cacheable) {
            try {
                if (scope == null) scope = new Scope();
                if (!scope.step(false)) return;
                if (scope.ready) cached = compiler.countCatalog(target, scope.required, scope.omitted, scope.supplied);
            } catch (RuntimeException failure) {
                budget.failedLookup("count_lookup", failure);
            }
            closeScope();
        }
        if (cached != null) {
            closure = cached.closure();
            stage = Stage.ADMIT;
        } else {
            discovery = new CountClosureCompilation<>(compiler, target, seeds.keySet(), excluded, budget,
                    terminal ? external : Set.of());
            stage = Stage.DISCOVER;
        }
    }

    private void closeScope() {
        if (scope != null) scope.close();
        scope = null;
    }

    private boolean publish() {
        if (cached != null) {
            budget.note("count_catalog", "reused; recipes=" + model.recipes.size() + "; materials=" + model.keys.size());
            return true;
        }
        if (!cacheable || !compiler.reuseCountCatalogs() || !GraphCompiler.cacheableCountCatalog(
                closure.weight() + external.size(), seeds.size(), excluded.size(), external.size())) return true;
        try {
            if (scope == null) scope = new Scope();
            if (!scope.step(true)) return false;
            if (!scope.ready) return true;
            if (publication == null) {
                publication = new CountCatalog.Publication<>(model, closure.incidences(), budget);
                if (budget.yieldRequested()) return false;
            }
            if (!publication.step()) return false;
            if (publication.result() != null)
                compiler.rememberCountCatalog(target, scope.required, scope.omitted, scope.supplied, publication.result());
        } catch (RuntimeException failure) {
            budget.failedPreparation("count_publish", failure);
        }
        return true;
    }

    @Override public RecipeCountModel<K> take() {
        if (stage != Stage.DONE) throw new IllegalStateException("Incomplete count model");
        var result = model;
        model = null;
        return result;
    }

    private void closePublication() {
        closeScope();
        if (publication != null) publication.close();
        publication = null;
    }

    @Override public void close() {
        closePublication();
        if (discovery != null) discovery.close();
        if (translation != null) translation.close();
        translation = null;
        goals = null;
        index = null;
        if (production != null) production.close();
        production = null;
        if (model != null) model.close();
        discovery = null;
        cached = null;
        closure = null;
        model = null;
        rows = null;
        stage = Stage.DONE;
    }
}
