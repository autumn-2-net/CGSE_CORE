// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Dominance is exact even for 88-bit cross-products and a late common parent. */
public final class CountPackingDemandTest {
    public static void main(String[] args) {
        for (int gap : new int[]{1, 64}) {
            folded(gap, false);
            folded(gap, true);
        }
        for (boolean signed : new boolean[]{false, true}) {
            for (int a = 0; a < 3; a++) for (int b = 0; b < 3; b++) if (a != b) {
                verify(signed, new int[]{a, b, 3 - a - b}, false);
                verify(signed, new int[]{a, b, 3 - a - b}, true);
            }
        }
        System.out.println("Packing demands: permutations, exact products, near misses, signed prefixes and fixed terms passed");
    }

    private static Constraint source(long[] values, long bound, int fixed) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int j = 0; j < values.length; j++) if (values[j] != 0) terms.put(j, valueOf(values[j]));
        terms.put(63, valueOf(fixed));
        return new Constraint(terms, valueOf(bound + fixed));
    }

    private static void verify(boolean signed, int[] order, boolean crossing) {
        var lo = new BigInteger[64];
        var hi = new BigInteger[64];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ZERO);
        Arrays.fill(hi, 0, 8, signed ? valueOf(3) : ONE);
        lo[63] = hi[63] = ONE;
        long base = 1L << 42;
        long target = 3 * base + 3;
        var p = new long[8];
        var q = new long[8];
        var r = new long[8];
        for (int i = 0; i < 7; i++) {
            p[i] = -(base + i);
            q[i] = 2 * p[i] - (i & 1);
            r[i] = 2 * p[i] - (1 - (i & 1));
        }
        if (crossing) q[0] += 2; // x0=x1=x2=1 meets p and r but now fails q by one
        var demand = List.of(source(p, -target, -17), source(q, -2 * target, -13), source(r, -2 * target, -19));
        var rows = new ArrayList<Constraint>();
        rows.add(source(new long[]{1, 1, 1, 1, 1, 1, 1, signed ? -1 : 1}, 4, 2));
        rows.add(source(new long[]{1, 2, 3, 4, 5, 6, 7, signed ? -2 : 8}, 15, 6));
        for (int i : order) rows.add(demand.get(i));
        var view = new CountModelViews.View("demand-order", List.copyOf(rows), lo, hi,
                new CountModelViews.Shape(64, 42, 45, 8), null, CountModelViews.Semantics.EQUIVALENT, null);
        var budget = new PlanningBudget(0, 2_000_000, 2L << 20, () -> false, System::nanoTime);
        try (var s = CountPackingChecks.structure(view, new CountModelViews.Domains(lo, hi, 0), budget)) {
            if (crossing) {
                if (s != null) throw new AssertionError("Incomparable demands lost in a shared positive cone");
            } else {
                if (s == null || s.matrix.length != 2 || !rows.get(s.demandRow).equals(demand.get(0)))
                    throw new AssertionError("Missing common demand for " + Arrays.toString(order) + ", signed=" + signed);
                var x = lo.clone();
                for (int mask = 0; mask < 256; mask++) {
                    for (int j = 0; j < 8; j++) x[j] = valueOf((mask >> j) & 1);
                    boolean compressed = dot(s, s.profit, x) >= s.target;
                    for (int i = 0; i < s.matrix.length; i++) compressed &= dot(s, s.matrix[i], x) <= s.rhs[i];
                    if (compressed != s.accepts(x)) throw new AssertionError("Lost a demand at " + mask);
                }
                var cut = s.explain(new double[]{1, 2});
                var proof = new CountProof.Derivation("demand", 64, rows.stream().map(CountProof::row).toList(),
                        List.of(new CountProof.Combination(cut.parents(), cut.divisor(), CountProof.row(cut.row()))));
                if (CountProof.verify(proof, 100_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("Explanation left original coordinates");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Workspace leaked");
    }

    // The incomparable supports can collide modulo 64. Both become
    // redundant only after a stronger common request arrives.
    private static void folded(int gap, boolean common) {
        int n = 130;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        lo[n - 1] = ONE;
        var rows = new ArrayList<Constraint>();
        var minus = ONE.negate();
        rows.add(new Constraint(Map.of(0, ONE, gap, ONE, 2 * gap, ONE, n - 1, ONE), TWO));
        rows.add(new Constraint(Map.of(0, minus, gap, minus), minus));
        rows.add(new Constraint(Map.of(0, minus, 2 * gap, minus), minus));
        if (common) rows.add(new Constraint(Map.of(0, minus), minus));
        var view = new CountModelViews.View("common", List.copyOf(rows), lo, hi,
                new CountModelViews.Shape(n, common ? 9 : 8, 1, n - 1), null,
                CountModelViews.Semantics.EQUIVALENT, null);
        var budget = new PlanningBudget(0, 2_000_000, 2L << 20, () -> false, System::nanoTime);
        try (var s = CountPackingChecks.structure(view, new CountModelViews.Domains(lo, hi, 0), budget)) {
            if (s == null) {
                if (common) throw new AssertionError("Missed a late common demand");
                return;
            }
            for (int bits = 0; bits < 8; bits++) {
                var x = lo.clone();
                for (int i = 0; i < 3; i++) if ((bits & (1 << i)) != 0) x[i * gap] = ONE;
                boolean feasible = dot(s, s.profit, x) >= s.target;
                for (int i = 0; i < s.matrix.length; i++) feasible &= dot(s, s.matrix[i], x) <= s.rhs[i];
                if (feasible != s.accepts(x) || feasible != (bits == 1))
                    throw new AssertionError("Incorrect sparse support or fixed offset");
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Retained sparse view");
        }
    }

    private static long dot(CountPackingStructure s, long[] row, BigInteger[] x) {
        long value = 0;
        for (int j = 0; j < row.length; j++) {
            long width = s.span == null ? 1 : s.span[j];
            long amount = x[s.columns[j]].longValueExact();
            if (s.reversed != null && s.reversed[j]) amount = width - amount;
            value += row[j] / width * amount;
        }
        return value;
    }
}
