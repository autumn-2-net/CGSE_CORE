// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.function.IntConsumer;

/** Standalone tests own their input tables and drain the same private cursors as the portfolio. */
final class CountEqualityQueries {
    private CountEqualityQueries() {}

    static long terms(List<ExactLinearProgram.Constraint> rows) {
        return rows.stream().mapToLong(r -> r.terms().size()).sum();
    }

    static CountSupportedSearch search(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                                       PlanningBudget budget, boolean domains, Runnable blocked) {
        return CountSupportedSearch.create(rows, low, high, terms(rows), budget, domains, blocked, null);
    }

    static CountEqualitySupport create(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                       BigInteger[] high, PlanningBudget budget) {
        var support = CountEqualitySupport.create(rows, low, high, terms(rows), budget, null);
        if (support == null) return null;
        try {
            while (!support.prepare()) {}
            if (support.paired()) return support;
            support.close();
            return null;
        } catch (RuntimeException | Error failure) {
            support.close();
            throw failure;
        }
    }

    static void expand(CountEqualitySupport support, IntConsumer wake) {
        while (!support.expandDomains(wake)) {}
    }

    static CountEqualitySupport.Result propagate(CountEqualitySupport support, int row,
                                                  BigInteger[] low, BigInteger[] high) {
        return propagate(support, row, low, high, null);
    }

    static CountEqualitySupport.Result propagate(CountEqualitySupport support, int row,
                                                  BigInteger[] low, BigInteger[] high, int[] masks) {
        while (!support.propagate(row, low, high, masks)) {}
        return support.result();
    }
}
