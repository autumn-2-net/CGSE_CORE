// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountInterfaceLayout.Block;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Apply an interface valuation once, retaining the block's immutable sparse coefficients. */
final class CountInterfaceRows {
    private final List<Constraint> rows;
    private int parameter;
    private BigInteger bound;

    CountInterfaceRows(Block block) {
        rows = new ArrayList<>(block.rows.size());
    }

    boolean step(Block block, BigInteger[] values, PlanningBudget budget) {
        while (rows.size() < block.rows.size()) {
            var row = block.rows.get(rows.size());
            var base = row.base();
            if (parameter < row.parameters().size()) {
                if (bound == null) bound = base.upper();
                var term = row.parameters().get(parameter++);
                bound = CountPrimalGraph.subtract(bound, term.getValue(), values[term.getKey()], budget);
            } else {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                rows.add(bound == null || bound.equals(base.upper()) ? base : new Constraint(base.terms(), bound));
                bound = null;
                parameter = 0;
            }
            if (!budget.continueTurn()) return false;
        }
        return true;
    }

    List<Constraint> result() { return rows; }
}
