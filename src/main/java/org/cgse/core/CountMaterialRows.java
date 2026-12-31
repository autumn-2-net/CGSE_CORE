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
    private final BigInteger[] bounds;
    private int column, row, offset;
    private GraphCatalogIndex.Ports indexed;
    private Iterator<K> ports;
    private boolean outputs;
    private ExactLinearProgram.RowBuilder missing;

    CountMaterialRows(RecipeCountModel<K> model, CountCatalog<K> cached, GraphCatalogIndex<K> index,
                      Map<K, Map<Integer, BigInteger>> shared) {
        this.model = model;
        this.budget = model.budget;
        this.cached = cached;
        this.index = index;
        this.shared = shared;
        boolean cold = cached == null && shared.isEmpty();
        builders = cold ? new ExactLinearProgram.RowBuilder[model.keys.size()] : null;
        bounds = cold ? new BigInteger[model.keys.size()] : null;
    }

    boolean step() {
        do {
            if (builders != null && column < model.recipes.size()) {
                appendPort();
            } else if (row == model.keys.size()) return true;
            else if (builders == null) overlay();
            else {
                // A paid incidence already calculated this balance. Transfer
                // the builder in constant time, without another term scan.
                K key = model.keys.get(row);
                if (builders[row] != null) {
                    budget.checkpoint();
                    append(key, builders[row].build(bounds[row]));
                    builders[row] = null;
                    bounds[row] = null;
                } else if (!model.external.contains(key)) {
                    // An independent demand or a zero-delta indexed port
                    // still needs a current RHS, even on a cold request.
                    budget.check();
                    append(key, new ExactLinearProgram.Constraint(Map.of(), rhs(key)));
                }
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
                budget.check();
                add(index.resource(indexed.changed()[offset]), indexed.changes()[offset].negate());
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
                budget.check();
                add(key, null);
                return;
            }
        }
        column++;
        indexed = null;
        ports = null;
        offset = 0;
        outputs = false;
    }

    private void add(K key, BigInteger value) {
        var id = model.ids.get(key);
        if (id == null || model.external.contains(key)) return;
        if (builders[id] == null) {
            builders[id] = new ExactLinearProgram.RowBuilder();
            bounds[id] = rhs(key);
        }
        if (value == null) value = RecipeCountModel.coefficient(model.recipes.get(column), key);
        if (value.signum() != 0) builders[id].add(column, value);
    }

    private void overlay() {
        K key = model.keys.get(row);
        if (missing == null) {
            if (cached != null) budget.cacheScan();
            if (cached == null || !model.external.contains(key)) budget.check();
            if (model.external.contains(key)) { row++; return; }
            var terms = cached == null ? shared.get(key) : cached.terms.get(row);
            if (terms != null) {
                append(key, new ExactLinearProgram.Constraint(terms, rhs(key)));
                row++;
            } else {
                // A new goal or previously supplied material can lack a
                // donor row. Rebuild it from every current recipe.
                missing = new ExactLinearProgram.RowBuilder();
                column = 0;
            }
        } else if (column < model.recipes.size()) {
            var recipe = model.recipes.get(column);
            budget.operations(PlanningBudget.Operation.SCAN, 0, 2);
            if (recipe.inputs().containsKey(key) || recipe.outputs().containsKey(key)) {
                budget.check();
                var value = RecipeCountModel.coefficient(recipe, key);
                if (value.signum() != 0) missing.add(column, value);
            }
            column++;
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
