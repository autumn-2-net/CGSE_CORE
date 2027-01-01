// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;

/**
 * One sparse propagation pass. A live conservation cursor can lend its
 * turn to sparse propagation without losing its memory allowance or being
 * rebuilt. A declined pass has neither a model nor a negative conclusion.
 */
final class QuantityPropagation<K> implements AlgorithmRequests.Task<Boolean> {
    private enum Stage { MODEL, OPENING, RETURNS, ROWS, PROPAGATE, PREFIX, DONE }
    private final K target;
    private final long amount;
    private final boolean force, checkReturns;
    private final PlanningBudget budget;
    private final MissingStockAnalysis<K> opening;
    private final ConservationAnalysis<K> pending;
    private final CountModelCompilation<K> compilation;
    private Stage stage;
    private RecipeCountModel<K> model;
    private ReturnedStockBounds<K> returns;
    private QuantityRows<K> rows;
    private CountBounds bounds;
    private BigInteger[] lower;
    private boolean blocked;

    QuantityPropagation(K target, long amount, boolean force, GraphMode mode, PlanningBudget budget,
                        MissingStockAnalysis<K> opening, CountModelCompilation<K> compilation,
                        ConservationAnalysis<K> pending) {
        this.target = target;
        this.amount = amount;
        this.force = force;
        this.budget = budget;
        this.opening = opening;
        this.compilation = compilation;
        this.pending = pending;
        checkReturns = mode == GraphMode.FULL;
        stage = pending == null ? Stage.MODEL : Stage.OPENING;
    }

    @Override public boolean step() {
        do {
            budget.checkpoint();
            switch (stage) {
                case MODEL -> {
                    if (!compilation.step()) return false;
                    model = compilation.take();
                    compilation.close();
                    if (model == null || pending != null && budget.availableBytes() < pending.workspaceBytes())
                        return decline();
                    stage = pending == null ? Stage.OPENING : Stage.RETURNS;
                }
                case OPENING -> {
                    // An unfinished optimistic closure proves nothing. Give
                    // back its resources before resuming the retained proof.
                    String prior = budget.failureDetail();
                    try {
                        if (!opening.step()) return false;
                    } catch (PlanningBudget.Exhausted stop) {
                        if (stop.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw stop;
                        budget.failureDetail(prior);
                        return decline();
                    }
                    if (opening.blocked()) return finish(true);
                    stage = model == null ? Stage.MODEL : Stage.RETURNS;
                }
                case RETURNS -> {
                    if (checkReturns) {
                        if (returns == null) returns = new ReturnedStockBounds<>(model);
                        if (!returns.step()) return false;
                    }
                    rows = new QuantityRows<>(model, returns, target, amount, force);
                    stage = Stage.ROWS;
                }
                case ROWS -> {
                    if (!rows.step(opening)) return false;
                    opening.close();
                    bounds = new CountBounds(model.recipes.size(), rows, budget);
                    rows = null;
                    stage = Stage.PROPAGATE;
                    return false;
                }
                case PROPAGATE -> {
                    if (!bounds.step()) return false;
                    if (bounds.blocked()) {
                        budget.note("quantity_bounds", "proven_blocked; recipes=" + model.recipes.size() + "; keys=" + model.keys.size());
                        return finish(true);
                    }
                    lower = bounds.lowerBounds();
                    stage = Stage.PREFIX;
                }
                case PREFIX -> {
                    if (returns != null) {
                        if (!returns.prefixStep(lower)) return false;
                        if (returns.prefixBlocked()) {
                            budget.note("quantity_returns", "proven_blocked; return prefix");
                            return finish(true);
                        }
                    }
                    return finish(false);
                }
                case DONE -> { return true; }
            }
        } while (!budget.yieldRequested());
        return false;
    }

    private boolean decline() {
        if (model != null) model.close();
        model = null;
        return finish(false);
    }

    private boolean finish(boolean blocked) {
        this.blocked = blocked;
        stage = Stage.DONE;
        return true;
    }

    boolean blocked() { return blocked; }
    @Override public Boolean result() { return blocked; }

    RecipeCountModel<K> take() {
        if (stage != Stage.DONE || blocked) throw new IllegalStateException("No complete quantity model");
        var ready = model;
        model = null;
        return ready;
    }

    @Override public void close() {
        if (bounds != null) bounds.close();
        if (returns != null) returns.close();
        if (model != null) model.close();
        compilation.close();
        opening.close();
        model = null;
        bounds = null;
        returns = null;
        rows = null;
        lower = null;
        stage = Stage.DONE;
    }
}
