// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;

/** Validate a fixed point in original or shifted coordinates. The caller
 * owns the assignment and cannot change it until the check completes. */
final class CountRowCheck {
    private int index;
    private Iterator<Map.Entry<Integer, BigInteger>> terms;
    private BigInteger left;
    private boolean failed;

    boolean failed() { return failed; }

    void reset() {
        index = 0;
        terms = null;
        left = null;
        failed = false;
    }

    boolean step(List<Constraint> rows, BigInteger[] values, PlanningBudget budget) {
        return check(rows, values, null, budget);
    }

    boolean stepOffsets(List<Constraint> rows, int[] offsets, PlanningBudget budget) {
        return check(rows, null, offsets, budget);
    }

    private boolean check(List<Constraint> rows, BigInteger[] values, int[] offsets, PlanningBudget budget) {
        if (failed) return true;
        while (index < rows.size()) {
            if (terms == null) {
                var row = rows.get(index);
                terms = row.terms().entrySet().iterator();
                left = row.upper();
            }
            if (terms.hasNext()) {
                var term = terms.next();
                int id = term.getKey();
                BigInteger value = values != null ? values[id] : BigInteger.valueOf(offsets[id]);
                var coefficient = term.getValue();
                if (Math.max(value.bitLength(), coefficient.bitLength()) <= Long.SIZE) {
                    budget.wordOperations(1, 1);
                    if (value.signum() != 0) left = left.subtract(coefficient.multiply(value));
                } else {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    left = CountPrimalGraph.subtract(left, coefficient, value, budget);
                }
            } else {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
            }
            if (!terms.hasNext()) {
                if (left.signum() < 0) {
                    failed = true;
                    return true;
                }
                index++;
                terms = null;
            }
            if (budget.yieldRequested()) return index == rows.size();
        }
        return true;
    }
}
