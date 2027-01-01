// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Iterator;
import java.util.Map;
import java.util.Set;

/**
 * Opening inventory for one fixed word. The required stock is the greater
 * of the prefix draw and the delivery + reserve goal less the final delta.
 * A returned input has a delta entry even when its net use is zero.
 *
 * Both assemblers consume this cursor in delta/target/reserve order. They
 * own their maps, rejection policy and proof scope. Verification separately
 * checks the proposed amounts against the physical fold.
 */
final class PlanFunding<K> {
    private final SequenceSummary<K> summary;
    private final K target;
    private final long amount;
    private final Map<K, Long> seeds, stock;
    private final Set<K> external;
    private final Map<K, BigInteger> initial, missing;
    private final Iterator<K> changes, reserves;
    private boolean addTarget;
    private boolean wide;

    PlanFunding(SequenceSummary<K> summary, K target, long amount, Map<K, Long> seeds,
                Map<K, Long> stock, Set<K> external, Map<K, BigInteger> initial, Map<K, BigInteger> missing) {
        this.summary = summary;
        this.target = target;
        this.amount = amount;
        this.seeds = seeds;
        this.stock = stock;
        this.external = external;
        this.initial = initial;
        this.missing = missing;
        changes = summary.delta().keySet().iterator();
        addTarget = !summary.delta().containsKey(target);
        reserves = seeds.keySet().iterator();
    }

    boolean hasNext() { return changes.hasNext() || addTarget || reserves.hasNext(); }
    boolean wide() { return wide; }

    /** A visit consumes one entry, including a reserve previously paid as a delta. */
    K step(PlanningBudget budget) {
        K key;
        if (changes.hasNext()) key = changes.next();
        else if (addTarget) { addTarget = false; key = target; }
        else {
            key = reserves.next();
            if (key.equals(target) || summary.delta().containsKey(key)) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                return null;
            }
        }
        budget.charge(1);
        return charge(key) ? key : null;
    }

    /** Repricing is legal only for an increased reserve on the same word. */
    boolean charge(K key) {
        var goal = BigInteger.valueOf(seeds.getOrDefault(key, 0L));
        if (key.equals(target)) goal = goal.add(BigInteger.valueOf(amount));
        var required = summary.required(key).max(goal.subtract(summary.delta(key)));
        if (required.signum() <= 0) return false;
        initial.put(key, required);
        wide |= required.bitLength() > Long.SIZE - 1;
        if (external.contains(key)) return false;
        var deficit = required.subtract(PlanningInventory.exactAmount(stock, key));
        if (deficit.signum() <= 0) return false;
        missing.put(key, deficit);
        return true;
    }
}
