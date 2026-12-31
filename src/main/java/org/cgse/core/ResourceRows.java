// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;

/**
 * Exact non-increase test on the original allowed domain. Neither a
 * projected LP, an elimination basis nor prices from another inventory
 * can justify skipping an unexamined supplier. The caller checks the
 * signs, external boundary and strict deficit separately.
 */
final class ResourceRows<K> {
    private final Iterator<GraphRecipe<K>> recipes;
    private final Function<K, BigInteger> weight;
    private final Map<K, BigInteger> support;
    private final PlanningBudget budget;
    private GraphRecipe<K> recipe;
    private Iterator<Map.Entry<K, BigInteger>> prices;
    private Iterator<Map.Entry<K, Long>> ports;
    private BigInteger delta;
    private boolean debit, complete, valid;

    ResourceRows(List<GraphRecipe<K>> domain, Map<K, BigInteger> weights, PlanningBudget budget) {
        this(domain, weights::get, weights, budget);
    }

    ResourceRows(List<GraphRecipe<K>> domain, Map<K, Integer> ids, BigInteger[] vector, PlanningBudget budget) {
        this(domain, key -> vector[ids.get(key)], null, budget);
    }

    private ResourceRows(List<GraphRecipe<K>> domain, Function<K, BigInteger> weight,
                         Map<K, BigInteger> support, PlanningBudget budget) {
        recipes = domain.iterator();
        this.weight = weight;
        this.support = support;
        this.budget = budget;
    }

    boolean step() {
        if (complete) return true;
        do {
            if (recipe == null) {
                if (!recipes.hasNext()) {
                    valid = complete = true;
                    return true;
                }
                recipe = recipes.next();
                delta = BigInteger.ZERO;
                if (support != null && support.size() < recipe.inputs().size() + (long) recipe.outputs().size())
                    prices = support.entrySet().iterator();
                else {
                    debit = false;
                    ports = recipe.outputs().entrySet().iterator();
                }
            }
            budget.check();
            if (prices != null) {
                if (prices.hasNext()) {
                    var term = prices.next();
                    add(term.getValue(), RecipeCountModel.change(recipe, term.getKey()));
                    if (prices.hasNext()) continue;
                }
                prices = null;
            } else {
                if (ports.hasNext()) {
                    var port = ports.next();
                    K key = port.getKey();
                    var value = weight.apply(key);
                    if (value != null) add(value, debit ? -RecipeCountModel.consumed(recipe, key, port.getValue()) : port.getValue());
                    if (ports.hasNext()) continue;
                }
                if (!debit && !recipe.inputs().isEmpty()) {
                    debit = true;
                    ports = recipe.inputs().entrySet().iterator();
                    continue;
                }
            }
            if (delta.signum() > 0) return complete = true;
            recipe = null;
            // The final paid operation completes the verdict, including at
            // an exact slice boundary. No extra turn solely to publish.
            if (!recipes.hasNext()) valid = complete = true;
        } while (!complete && budget.continueTurn());
        return complete;
    }

    private void add(BigInteger value, long units) {
        if (units == 0 || value.signum() == 0) return;
        int extra = (value.bitLength() - 1) / Long.SIZE;
        if (extra != 0) budget.charge(extra);
        delta = delta.add(value.multiply(BigInteger.valueOf(units)));
    }

    boolean valid() { return complete && valid; }
}
