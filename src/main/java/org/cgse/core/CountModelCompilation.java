// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Single-owner all-source model preparation. A partially assembled balance
 * or production obligation can never be used as a proof domain. */
final class CountModelCompilation<K> implements AutoCloseable {
    private enum Stage { LOOKUP, DISCOVER, ADMIT, MATERIALS, PRODUCTION, PUBLISH, DONE }

    private final GraphCompiler<K> compiler;
    private final K target;
    private final long amount;
    private final Map<K, Long> stock, seeds;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean force, terminal;
    private final PlanningBudget budget;
    private final int keyScans;
    private Stage stage = Stage.LOOKUP;
    private CountCatalog<K> cached;
    private CountClosureCompilation<K> discovery;
    private GraphCompiler.CountClosure<K> closure;
    private RecipeCountModel<K> model;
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
        keyScans = !terminal && GraphCompiler.cacheableCountCatalog(0, seeds.size(), excluded.size(), external.size())
                ? 1 + seeds.size() + excluded.size() + external.size() : 0;
    }

    boolean step() {
        if (stage == Stage.DONE) return true;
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
                    stage = model == null ? Stage.DONE : Stage.MATERIALS;
                }
                case MATERIALS -> {
                    if (rows == null) rows = rows();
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
                    publish();
                    stage = Stage.DONE;
                }
                case DONE -> { return true; }
            }
        } while (!budget.yieldRequested());
        return stage == Stage.DONE;
    }

    private void lookup() {
        if (keyScans != 0) {
            budget.cacheScans(keyScans);
            try {
                cached = compiler.countCatalog(target, seeds.keySet(), excluded, external);
            } catch (RuntimeException failure) {
                budget.failedLookup("count_lookup", failure);
            }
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

    private CountMaterialRows<K> rows() {
        if (cached != null && cached.borrowRows) return new CountMaterialRows<>(model, cached, null, Map.of());
        budget.cacheScan();
        var index = compiler.catalogIndex();
        if (cached == null && !terminal && compiler.reuseCountCatalogs()) {
            budget.cacheScan();
            var donor = compiler.countRowDonor();
            if (donor != null) {
                var shared = donor.unchangedRows(model.recipes, model.keys, external, budget, index);
                compiler.countOverlap(!shared.isEmpty());
                if (!shared.isEmpty()) return new CountMaterialRows<>(model, null, index, shared);
            }
        }
        return new CountMaterialRows<>(model, null, index, Map.of());
    }

    private void publish() {
        if (cached != null) {
            budget.note("count_catalog", "reused; recipes=" + model.recipes.size() + "; materials=" + model.keys.size() +
                    (cached.borrowRows ? "" : "; closure_only"));
        } else if (keyScans != 0 && compiler.reuseCountCatalogs() && GraphCompiler.cacheableCountCatalog(
                closure.weight() + external.size(), seeds.size(), excluded.size(), external.size())) {
            budget.prepareCache("count_publish", () -> {
                var snapshot = budget.tryCacheScan(keyScans) ? CountCatalog.snapshot(model, closure.incidences(), budget) : null;
                if (snapshot != null) compiler.rememberCountCatalog(target, seeds.keySet(), excluded, external, snapshot);
            });
        }
    }

    RecipeCountModel<K> take() {
        if (stage != Stage.DONE) throw new IllegalStateException("Incomplete count model");
        var result = model;
        model = null;
        return result;
    }

    @Override public void close() {
        if (discovery != null) discovery.close();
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
