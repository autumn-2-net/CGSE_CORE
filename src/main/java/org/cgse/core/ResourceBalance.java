// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.function.Function;

/** Evaluate a previously checked price system on a different marking.
 * This is actual, interruptible integer search, never a free cache hit. */
final class ResourceBalance<K> implements AutoCloseable {
    private final List<QuantityReceipts.Term<K>> terms;
    private final Function<K, BigInteger> available, required;
    private final PlanningBudget budget;
    private BigInteger deficit = BigInteger.ZERO;
    private int position;
    private final long ticks;
    private final QuantityReceipts<K> owner;
    private QuantityReceipts<K>.Writer copy;

    ResourceBalance(List<QuantityReceipts.Term<K>> terms, Function<K, BigInteger> available,
                    Function<K, BigInteger> required, PlanningBudget budget, long ticks, QuantityReceipts<K> owner) {
        this.terms = terms;
        this.available = available;
        this.required = required;
        this.budget = budget;
        this.ticks = ticks;
        this.owner = owner;
    }

    long ticks() { return ticks; }

    // For non-negative amounts, |needed - opening| cannot exceed the
    // larger operand. No subtraction or multiplication of prices here.
    static long cost(BigInteger price, BigInteger needed, BigInteger opening) {
        int width = Math.max(needed.bitLength(), opening.bitLength());
        return PlanningBudget.operationTicks(PlanningBudget.Operation.INTEGER, price.bitLength()) +
                PlanningBudget.WORK_SCALE * extra(price, width);
    }

    private static long extra(BigInteger price, int bits) {
        return (bits - 1L) / Long.SIZE * ((price.bitLength() + 63L) / Long.SIZE);
    }

    boolean step() {
        if (position == 0) copy = owner.writer(budget);
        while (position < terms.size()) {
            var term = terms.get(position++);
            budget.operation(PlanningBudget.Operation.INTEGER, term.price().bitLength());
            var goal = required.apply(term.key());
            var opening = available.apply(term.key());
            deficit = add(deficit, term.price(), goal, opening, budget);
            // All recipe rows were already verified for this catalog.
            // Only a complete strict deficit creates a new reusable box.
            if (copy != null) {
                try {
                    copy.add(term.key(), term.price(), opening, goal);
                } catch (RuntimeException failure) {
                    close();
                    if (blocked()) PlanRetention.secondaryFailure(budget, "quantity_cache", failure);
                    else budget.failedPreparation("quantity_cache", failure);
                }
            }
            if (position < terms.size() && !budget.continueTurn()) return false;
        }
        if (copy != null && blocked()) copy.publish();
        close();
        return true;
    }

    @Override public void close() {
        if (copy != null) { copy.close(); copy = null; }
    }

    boolean blocked() { return position == terms.size() && deficit.signum() > 0; }

    static BigInteger add(BigInteger total, BigInteger weight, BigInteger needed,
                          BigInteger opening, PlanningBudget budget) {
        var delta = needed.subtract(opening);
        if (delta.bitLength() > Long.SIZE) budget.charge(extra(weight, delta.bitLength()));
        return total.add(weight.multiply(delta));
    }
}
