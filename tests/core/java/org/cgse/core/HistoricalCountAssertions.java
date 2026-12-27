// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;

/** Dependency-free exact witness check used by migrated historical probes. */
final class HistoricalCountAssertions {
    /** Check any published point. The calling test owns its UNKNOWN policy. */
    static BigInteger[] result(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                               BigInteger[] point, boolean infeasible) {
        if (point == null) return null;
        if (infeasible) throw new AssertionError("Simultaneous witness and infeasibility");
        verify(rows, lower, upper, point);
        return point;
    }

    /** Only for LCG tests retaining their own certificate. An open derivation can
     * replay successfully without proving the whole domain infeasible. */
    static BigInteger[] retained(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                                 CountLcg solver) {
        var proof = solver.certificate();
        boolean infeasible = solver.infeasible();
        if (infeasible != (proof != null && proof.closed()))
            throw new AssertionError("Infeasibility and certificate closure disagree");
        return result(rows, lower, upper, solver.counts(), infeasible);
    }

    static void verify(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper, BigInteger[] point) {
        if (point.length != lower.length || point.length != upper.length) throw new AssertionError("Dimension mismatch");
        for (int i = 0; i < point.length; i++) {
            if (point[i] == null || point[i].compareTo(lower[i]) < 0 || upper[i] != null && point[i].compareTo(upper[i]) > 0)
                throw new AssertionError("Count outside original domain: " + i);
        }
        for (var row : rows) {
            BigInteger activity = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) activity = activity.add(term.getValue().multiply(point[term.getKey()]));
            if (activity.compareTo(row.upper()) > 0) throw new AssertionError("Violated original row");
        }
    }
}
