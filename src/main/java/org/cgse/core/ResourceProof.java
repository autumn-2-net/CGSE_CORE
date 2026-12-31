// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;

/**
 * Independently check a proposed price system. A strict exact deficit
 * and non-increase on every allowed recipe are both necessary. A witness
 * from a restricted query cannot be promoted by merely changing its owner.
 */
final class ResourceProof<K> implements AutoCloseable {
    record Query<K>(Map<K, Long> stock, Set<K> external, Function<K, BigInteger> goal,
                    Set<String> excluded, QuantityReceipts<K> receipts) {
        // A projection is useful for finding a ray. A catalog-level
        // receipt must cover that catalog, even if given a shorter list.
        List<GraphRecipe<K>> scope(List<GraphRecipe<K>> domain) {
            return receipts == null ? domain : receipts.domain();
        }

        QuantityReceipts<K>.Lookup lookup(PlanningBudget budget) {
            return receipts.new Lookup(excluded, external, key -> PlanningInventory.exactAmount(stock, key), goal, budget);
        }
    }

    private final Query<K> query;
    private final PlanningBudget budget;
    private Iterator<K> keys;
    private final Function<K, BigInteger> prices;
    private final ResourceRows<K> rows;
    private QuantityReceipts<K>.Writer copy;
    private Iterator<String> exclusions;
    private BigInteger deficit = BigInteger.ZERO;
    private boolean complete, valid;

    ResourceProof(Query<K> query, List<GraphRecipe<K>> domain, Map<K, BigInteger> weights, PlanningBudget budget) {
        this(query, weights.keySet(), weights::get, new ResourceRows<>(query.scope(domain), query.excluded,
                weights::get, weights, budget), budget);
    }

    ResourceProof(Query<K> query, List<GraphRecipe<K>> domain, List<K> keys, Map<K, Integer> ids,
                  BigInteger[] weights, PlanningBudget budget) {
        this(query, keys, key -> weights[ids.get(key)], new ResourceRows<>(query.scope(domain), query.excluded,
                key -> { Integer index = ids.get(key); return index == null ? null : weights[index]; }, null, budget), budget);
    }

    private ResourceProof(Query<K> query, Collection<K> keys, Function<K, BigInteger> prices, ResourceRows<K> rows,
                          PlanningBudget budget) {
        this.query = query;
        this.keys = keys.iterator();
        this.prices = prices;
        this.rows = rows;
        this.budget = budget;
        if (query.receipts != null) copy = query.receipts.writer(budget);
    }

    boolean step() {
        if (complete) return true;
        if (keys == null) return verify();
        while (keys.hasNext()) {
            K key = keys.next();
            var weight = prices.apply(key);
            budget.operation(PlanningBudget.Operation.INTEGER, weight.bitLength());
            if (weight.signum() < 0 || weight.signum() > 0 && query.external.contains(key)) return reject();
            if (weight.signum() != 0) {
                var opening = PlanningInventory.exactAmount(query.stock, key);
                var goal = query.goal.apply(key);
                deficit = ResourceBalance.add(deficit, weight, goal, opening, budget);
                // Capture precisely the values that were priced, including
                // wide amounts. Never call a stock reader again for storage.
                if (copy != null) {
                    copy.add(key, weight, opening, goal);
                    if (copy.closed()) copy = null;
                }
            }
            if (!budget.continueTurn()) return false;
        }
        if (deficit.signum() <= 0) return reject();
        keys = null;
        if (copy != null) exclusions = query.excluded.iterator();
        return verify();
    }

    private boolean verify() {
        do {
            boolean last = rows.advance();
            if (last && !rows.valid()) return reject();
            if (last) valid = complete = true;
            if (copy != null && exclusions.hasNext()) {
                try {
                    copy.exclude(exclusions.next());
                } catch (RuntimeException failure) {
                    copy.close();
                    if (last) PlanRetention.secondaryFailure(budget, "quantity_cache", failure);
                    else budget.failedPreparation("quantity_cache", failure);
                }
                if (copy.closed()) copy = null;
            }
            if (last) {
                if (copy != null && !exclusions.hasNext()) copy.publish();
                close();
                return true;
            }
        } while (budget.continueTurn());
        return false;
    }

    private boolean reject() {
        complete = true;
        close();
        return true;
    }

    boolean valid() { return valid; }

    @Override public void close() {
        if (copy != null) { copy.close(); copy = null; }
    }
}
