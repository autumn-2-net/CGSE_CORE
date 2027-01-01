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
    private final Set<String> excluded;
    private final Function<K, BigInteger> weight;
    private final Map<K, BigInteger> support;
    private final PlanningBudget budget;
    private GraphRecipe<K> recipe;
    private Iterator<Map.Entry<K, BigInteger>> prices;
    private Iterator<Map.Entry<K, Long>> ports;
    private BigInteger delta;
    private boolean debit, complete, valid;

    ResourceRows(List<GraphRecipe<K>> domain, Map<K, BigInteger> weights, PlanningBudget budget) {
        this(domain, Set.of(), weights::get, weights, budget);
    }

    ResourceRows(List<GraphRecipe<K>> domain, Map<K, Integer> ids, BigInteger[] vector, PlanningBudget budget) {
        this(domain, Set.of(), key -> vector[ids.get(key)], null, budget);
    }

    ResourceRows(List<GraphRecipe<K>> domain, Set<String> excluded, Function<K, BigInteger> weight,
                 Map<K, BigInteger> support, PlanningBudget budget) {
        recipes = domain.iterator();
        this.excluded = excluded;
        this.weight = weight;
        this.support = support;
        this.budget = budget;
    }

    boolean step() {
        do { if (advance()) return true; } while (budget.continueTurn());
        return false;
    }

    boolean advance() {
        if (complete) return true;
        if (recipe == null) {
            if (!recipes.hasNext()) {
                valid = complete = true;
                return true;
            }
            recipe = recipes.next();
            if (excluded.contains(recipe.id())) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                return checkedRecipe();
            }
            delta = BigInteger.ZERO;
            if (support != null && support.size() < recipe.inputs().size() + (long) recipe.outputs().size())
                prices = support.entrySet().iterator();
            else {
                debit = false;
                ports = recipe.outputs().entrySet().iterator();
            }
        }
        budget.charge(1);
        if (prices != null) {
            if (prices.hasNext()) {
                var term = prices.next();
                add(term.getValue(), RecipeCountModel.change(recipe, term.getKey()));
                if (prices.hasNext()) return false;
            }
            prices = null;
        } else {
            if (ports.hasNext()) {
                var port = ports.next();
                K key = port.getKey();
                var value = weight.apply(key);
                if (value != null) add(value, debit ? -RecipeCountModel.consumed(recipe, key, port.getValue()) : port.getValue());
                if (ports.hasNext()) return false;
            }
            if (!debit && !recipe.inputs().isEmpty()) {
                debit = true;
                ports = recipe.inputs().entrySet().iterator();
                return false;
            }
        }
        if (delta.signum() > 0) return complete = true;
        return checkedRecipe();
    }

    private boolean checkedRecipe() {
        recipe = null;
        // The final paid operation completes the verdict, including at
        // an exact slice boundary. No extra turn solely to publish.
        if (!recipes.hasNext()) valid = complete = true;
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
