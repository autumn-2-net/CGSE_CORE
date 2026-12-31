// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.function.Function;

/** Evaluate a previously checked price system on a different marking.
 * This is actual, interruptible integer search, never a free cache hit. */
final class ResourceBalance<K> {
    private final List<QuantityReceipts.Term<K>> terms;
    private final Function<K, BigInteger> available, required;
    private final PlanningBudget budget;
    private BigInteger deficit = BigInteger.ZERO;
    private int position;

    ResourceBalance(List<QuantityReceipts.Term<K>> terms, Function<K, BigInteger> available,
                    Function<K, BigInteger> required, PlanningBudget budget) {
        this.terms = terms;
        this.available = available;
        this.required = required;
        this.budget = budget;
    }

    boolean step() {
        while (position < terms.size()) {
            var term = terms.get(position++);
            budget.operation(PlanningBudget.Operation.INTEGER, term.price().bitLength());
            deficit = add(deficit, term.price(), required.apply(term.key()), available.apply(term.key()), budget);
            if (position < terms.size() && !budget.continueTurn()) return false;
        }
        return true;
    }

    boolean blocked() { return position == terms.size() && deficit.signum() > 0; }

    static BigInteger add(BigInteger total, BigInteger weight, BigInteger needed,
                          BigInteger opening, PlanningBudget budget) {
        var delta = needed.subtract(opening);
        if (delta.bitLength() > Long.SIZE) {
            long extra = (delta.bitLength() - 1L) / Long.SIZE;
            budget.charge(extra * ((weight.bitLength() + 63L) / Long.SIZE));
        }
        return total.add(weight.multiply(delta));
    }
}
