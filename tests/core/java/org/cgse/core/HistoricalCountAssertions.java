// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.UnaryOperator;

/** Dependency-free exact witness check used by migrated historical probes. */
final class HistoricalCountAssertions {
    static ExactLinearProgram.Constraint row(long upper, long... terms) {
        var sparse = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < terms.length; i++)
            if (terms[i] != 0) sparse.put(i, BigInteger.valueOf(terms[i]));
        return new ExactLinearProgram.Constraint(sparse, BigInteger.valueOf(upper));
    }

    /** Exhaust the small signed boxes used by the original jump and portfolio probes. */
    static boolean possible(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
        for (int i = 0; i < low.length; i++) {
            if (high[i] == null) throw new IllegalArgumentException("Requires finite bounds");
            if (low[i].compareTo(high[i]) > 0) return false;
        }
        var point = low.clone();
        while (true) {
            if (satisfies(rows, point)) return true;
            int i = 0;
            while (i < point.length && point[i].equals(high[i])) {
                point[i] = low[i];
                i++;
            }
            if (i == point.length) return false;
            point[i] = point[i].add(BigInteger.ONE);
        }
    }

    private static boolean satisfies(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            BigInteger activity = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) activity = activity.add(term.getValue().multiply(point[term.getKey()]));
            if (activity.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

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

    /** Replay the supplied integer model, including signed auxiliaries. A
     * cycle proof may use only a subset of rows, never additional axioms. */
    static CountProof.Verdict replay(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                                     CountProof.Certificate proof, long checks) {
        if (proof == null || proof.variables() != lower.length || upper.length != lower.length)
            return CountProof.Verdict.INVALID;
        var allowed = new HashSet<CountProof.Row>();
        for (var row : rows) allowed.add(new CountProof.Row(row.terms(), row.upper()));
        boolean signed = false;
        for (int i = 0; i < lower.length; ++i) {
            signed |= lower[i].signum() < 0;
            allowed.add(new CountProof.Row(Map.of(i, BigInteger.ONE.negate()), lower[i].negate()));
            if (upper[i] != null) allowed.add(new CountProof.Row(Map.of(i, BigInteger.ONE), upper[i]));
        }
        if (!allowed.containsAll(proof.axioms())) return CountProof.Verdict.INVALID;
        if (!signed) return CountProof.verify(proof, checks);

        // x = lower + y, y >= 0. Row indices, dual multipliers and exact
        // integer divisions are invariant under this integral translation.
        UnaryOperator<CountProof.Row> shift = row -> {
            if (!row.validFor(lower.length, Integer.MAX_VALUE)) return row; // preserve invalid coordinates
            BigInteger b = row.upper();
            for (var term : row.terms().entrySet())
                b = b.subtract(lower[term.getKey()].multiply(term.getValue()));
            return new CountProof.Row(row.terms(), b);
        };
        var translated = new CountProof.Certificate(proof.scope(), lower.length,
                proof.axioms().stream().map(shift).toList(),
                proof.forbidden().stream().map(c -> c.stream().map(shift).toList()).toList(),
                proof.farkas(), proof.closed(), proof.derived().stream().map(step ->
                    new CountProof.Combination(step.parents(), step.divisor(), shift.apply(step.consequence()))).toList());
        return CountProof.verify(translated, checks);
    }

    static void verify(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper, BigInteger[] point) {
        if (point.length != lower.length || point.length != upper.length) throw new AssertionError("Dimension mismatch");
        for (int i = 0; i < point.length; i++) {
            if (point[i] == null || point[i].compareTo(lower[i]) < 0 || upper[i] != null && point[i].compareTo(upper[i]) > 0)
                throw new AssertionError("Count outside original domain: " + i);
        }
        if (!satisfies(rows, point)) throw new AssertionError("Violated original row");
    }
}
