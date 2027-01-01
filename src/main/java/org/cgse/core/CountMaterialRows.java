// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Materialize balance rows in closure order. A pause owns the current
 * column, its next port and the unfinished rows. Only a complete matrix
 * may be lent to another request. */
final class CountMaterialRows<K> {
    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final CountCatalog<K> cached;
    private final GraphCatalogIndex<K> index;
    private final Map<K, Map<Integer, BigInteger>> shared;
    private final ExactLinearProgram.RowBuilder[] builders;
    private final Set<K> seeded;
    private int column, row, offset;
    private GraphCatalogIndex.Ports indexed;
    private Iterator<K> ports;
    private boolean outputs;
    private ExactLinearProgram.RowBuilder missing;
    private Map<Integer, BigInteger> borrowed;
    private boolean pendingCoefficient;

    CountMaterialRows(RecipeCountModel<K> model, CountCatalog<K> cached, GraphCatalogIndex<K> index,
                      Map<K, Map<Integer, BigInteger>> shared, Set<K> seeded) {
        this.model = model;
        this.budget = model.budget;
        this.cached = cached;
        this.index = index;
        this.shared = shared;
        boolean cold = cached == null && shared.isEmpty();
        builders = cold ? new ExactLinearProgram.RowBuilder[model.keys.size()] : null;
        this.seeded = seeded;
    }

    boolean step() {
        do {
            if (builders != null && column < model.recipes.size()) {
                appendPort();
            } else if (row == model.keys.size()) return true;
            else if (builders == null) overlay();
            else {
                // Freeze in material order. Even a zero-delta indexed port
                // or an independent demand needs its own current RHS.
                K key = model.keys.get(row);
                if (!model.external.contains(key)) {
                    balanceCharge(key, builders[row] != null);
                    var upper = rhs(key);
                    append(key, builders[row] == null ? new ExactLinearProgram.Constraint(Map.of(), upper) :
                            builders[row].build(upper));
                    builders[row] = null;
                } else budget.checkpoint();
                row++;
            }
        } while (!budget.yieldRequested());
        return false;
    }

    private void appendPort() {
        var recipe = model.recipes.get(column);
        if (indexed == null && ports == null) {
            if (index != null) {
                budget.cacheScan();
                indexed = index.ports(recipe);
            }
            if (indexed == null) ports = recipe.inputs().keySet().iterator();
            return;
        }
        if (indexed != null) {
            if (offset < indexed.changed().length) {
                add(index.resource(indexed.changed()[offset]));
                offset++;
                return;
            }
        } else {
            if (!outputs && !ports.hasNext()) {
                outputs = true;
                ports = recipe.outputs().keySet().iterator();
            }
            if (ports.hasNext()) {
                K key = ports.next();
                if (outputs && recipe.inputs().containsKey(key)) {
                    budget.checkpoint();
                    return;
                }
                add(key);
                return;
            }
        }
        column++;
        indexed = null;
        ports = null;
        offset = 0;
        outputs = false;
    }

    private void add(K key) {
        var id = model.ids.get(key);
        if (id == null || model.external.contains(key)) {
            budget.charge(1);
            return;
        }
        if (builders[id] == null) {
            budget.operation(PlanningBudget.Operation.INTEGER, 0);
            builders[id] = new ExactLinearProgram.RowBuilder();
        } else budget.charge(1);
        var value = indexed == null ? RecipeCountModel.coefficient(model.recipes.get(column), key) :
                indexed.changes()[offset].negate();
        if (value.signum() != 0) builders[id].add(column, value);
    }

    // One existing work unit funds a row's first incidence and balance.
    // Split it across the actual visits. One integer handles the first
    // coefficient. The balance uses an integer, or two scans when a seed
    // was already captured in the order's goal table. A row without an
    // incidence still needs a full balance operation.
    private void balanceCharge(K key, boolean firstCoefficientPaid) {
        if (seeded.contains(key)) budget.wordOperations(firstCoefficientPaid ? 0 : 1, 1);
        else if (firstCoefficientPaid) budget.operation(PlanningBudget.Operation.INTEGER, 0);
        else budget.charge(1);
    }

    private void overlay() {
        K key = model.keys.get(row);
        if (cached != null && borrowed == null) {
            budget.cacheScan();
            // Exact scope matching already established the supplied keys.
            borrowed = cached.terms(row);
            if (borrowed == null) row++;
        } else if (missing == null) {
            if (cached == null && model.external.contains(key)) { budget.checkpoint(); row++; return; }
            balanceCharge(key, false);
            var terms = cached == null ? shared.get(key) : borrowed;
            borrowed = null;
            if (terms != null) {
                append(key, new ExactLinearProgram.Constraint(terms, rhs(key)));
                row++;
            } else {
                // A new goal or previously supplied material can lack a
                // donor row. Rebuild it from every current recipe.
                missing = new ExactLinearProgram.RowBuilder();
                column = 0;
            }
        } else if (pendingCoefficient) {
            budget.charge(1);
            var value = RecipeCountModel.coefficient(model.recipes.get(column), key);
            if (value.signum() != 0) missing.add(column, value);
            pendingCoefficient = false;
            column++;
        } else if (column < model.recipes.size()) {
            var recipe = model.recipes.get(column);
            budget.operations(PlanningBudget.Operation.SCAN, 0, 2);
            pendingCoefficient = recipe.inputs().containsKey(key) || recipe.outputs().containsKey(key);
            if (!pendingCoefficient) column++;
        } else {
            append(key, missing.build(rhs(key)));
            missing = null;
            row++;
        }
    }

    private BigInteger rhs(K key) {
        return PlanningInventory.exactAmount(model.stock, key).subtract(model.goal(key));
    }

    private void append(K key, ExactLinearProgram.Constraint row) {
        model.constraints.add(row);
        model.rowKeys.add(key);
    }
}
