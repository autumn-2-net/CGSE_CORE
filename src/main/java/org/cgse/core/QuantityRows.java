// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Add opening and gross-output obligations to an existing exact balance
 * model. The startup closure is in catalog order, the count model in
 * backward discovery order. Translate once using the model's own columns.
 * Neither order is allowed to change, even if a supplier is unreachable.
 */
final class QuantityRows<K> extends AbstractList<ExactLinearProgram.Constraint> implements RandomAccess {
    private final RecipeCountModel<K> model;
    private final List<ExactLinearProgram.Constraint> returned;
    private final List<ExactLinearProgram.Constraint> extra = new ArrayList<>();
    private final K target;
    private final long amount;
    private final Map<Integer, BigInteger> fresh;
    private BitSet unreachable;
    private int source, column;
    private boolean done;

    QuantityRows(RecipeCountModel<K> model, ReturnedStockBounds<K> returns, K target, long amount, boolean force) {
        this.model = model;
        this.target = target;
        this.amount = amount;
        fresh = force && !model.external.contains(target) ? new LinkedHashMap<>() : null;
        returned = returns == null ? List.of() : returns.cuts();
        if (!returned.isEmpty()) model.budget.note("quantity_returns", "retained_balance_rows=" + returned.size());
    }

    boolean step(MissingStockAnalysis<K> opening) {
        if (done) return true;
        var budget = model.budget;
        if (opening.hasInaccessible()) {
            // Space for this bit per column is covered by the live model's
            // per-recipe storage. Never allocate a second id table or a
            // collection of off-model recipe names.
            if (unreachable == null) unreachable = new BitSet(model.recipes.size());
            var columns = model.closure.bindings().columns;
            while (source < model.sourceCatalog.size()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (opening.inaccessible(source)) {
                    var row = model.sourceCatalog.get(source);
                    var id = columns.get(row.id());
                    if (id != null && model.recipes.get(id) == row) unreachable.set(id);
                }
                source++;
                if (!budget.continueTurn()) return false;
            }
        }
        if (fresh != null || unreachable != null && !unreachable.isEmpty()) {
            while (column < model.recipes.size()) {
                budget.charge(1);
                if (unreachable != null && unreachable.get(column)) {
                    // A net-zero return still needs a physical first firing.
                    extra.add(new ExactLinearProgram.Constraint(Map.of(column, BigInteger.ONE), BigInteger.ZERO));
                }
                if (fresh != null) {
                    // Gross output, never a net-gain assumption that might
                    // exclude a valid target-recycling route.
                    long out = model.recipes.get(column).executionOutputs().getOrDefault(target, 0L);
                    if (out != 0) fresh.put(column, BigInteger.valueOf(out).negate());
                }
                column++;
                if (!budget.continueTurn()) return false;
            }
        }
        if (fresh != null) extra.add(new ExactLinearProgram.Constraint(fresh, BigInteger.valueOf(amount).negate()));
        unreachable = null;
        return done = true;
    }

    @Override public int size() { return model.constraints.size() + returned.size() + extra.size(); }

    @Override public ExactLinearProgram.Constraint get(int index) {
        int more = index - model.constraints.size();
        if (more < 0) return model.constraints.get(index);
        return more < returned.size() ? returned.get(more) : extra.get(more - returned.size());
    }
}
