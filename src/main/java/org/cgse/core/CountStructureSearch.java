// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.function.Supplier;

/**
 * One structural offer. Defer matrix inspection and reservation to its first
 * paid visit. The owner queues each algorithm directly and controls coverage.
 */
final class CountStructureSearch implements CountCursor.Proving {
    private Supplier<CountCursor> open;
    private CountCursor cursor;

    private CountStructureSearch(Supplier<CountCursor> open) { this.open = open; }

    record Offers(CountStructureSearch cardinality, CountStructureSearch packing, CountAlgorithm repair) {}

    // Even an empty ticket changes the first tournament round. Check the
    // common domain before registration, without reserving either matrix.
    // Only the cardinality masks are limited to a single machine word.
    static Offers choices(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                          BigInteger[] high, PlanningBudget budget) {
        int free = 0;
        boolean binary = true;
        for (int i = 0; i < low.length; i++) {
            budget.wordOperations(0, 1);
            if (low[i].equals(high[i])) continue;
            if (high[i] == null || high[i].compareTo(low[i]) < 0) return new Offers(null, null, null);
            if (!CountBoolean.choice(low[i], high[i]))
                return new Offers(null, null, CountAlgorithm.RESIDUAL_FIT);
            if (low[i].signum() != 0) binary = false;
            free++;
        }
        return new Offers(free > 0 && free <= Long.SIZE ? cardinality(rows, low, high, budget) : null,
                binary ? packing(rows, low, high, budget) : null, CountAlgorithm.COVER_SEARCH);
    }

    static CountStructureSearch cardinality(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                            BigInteger[] high, PlanningBudget budget) {
        return new CountStructureSearch(() -> new CountCardinalitySearch(rows, low, high, budget));
    }

    static CountStructureSearch packing(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                        BigInteger[] high, PlanningBudget budget) {
        return new CountStructureSearch(() -> new CountBinPackingSearch(rows, low, high, budget));
    }

    // Cover and residual fit are disjoint on domain width. Use the admission
    // scan already paid by the two exact searches. Neither cursor needs to
    // allocate a matrix to discover that the other one owns this box.
    static CountStructureSearch repair(CountAlgorithm kind, List<ExactLinearProgram.Constraint> rows,
                                       BigInteger[] low, BigInteger[] high, PlanningBudget budget) {
        return switch (kind) {
            case COVER_SEARCH -> new CountStructureSearch(() -> CountCoverSearch.create(rows, low, high, budget));
            case RESIDUAL_FIT -> new CountStructureSearch(() -> CountResidualFit.create(rows, low, high, budget));
            default -> throw new IllegalArgumentException("Unsupported structural search " + kind);
        };
    }

    @Override public boolean step() {
        if (open != null) {
            cursor = open.get();
            open = null;
        }
        return cursor == null || cursor.step();
    }

    @Override public BigInteger[] counts() { return cursor == null ? null : cursor.counts(); }

    @Override public boolean infeasible() {
        return cursor instanceof CountCursor.Proving proof && proof.infeasible();
    }

    @Override public void close() {
        if (cursor != null) cursor.close();
        open = null;
        cursor = null;
    }
}
