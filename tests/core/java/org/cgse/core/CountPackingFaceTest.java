// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Compare the restricted packing search directly against every Boolean point. */
public final class CountPackingFaceTest {
    public static void main(String[] args) {
        var random = new Random(9617);
        for (int i = 0; i < 192; i++) box(random, i);
        wide();
        sourceFaces();
    }

    private static void box(Random random, int example) {
        int n = 2 + random.nextInt(7);
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        for (int j = 0; j < n; j++) {
            lo[j] = BigInteger.valueOf(random.nextInt(5) - 2);
            hi[j] = j % 4 == 3 ? lo[j] : lo[j].add(BigInteger.ONE);
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int m = 2 + random.nextInt(4);
        for (int r = 0; r < m; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            BigInteger b = BigInteger.valueOf(r == 0 ? -1 - random.nextInt(3 * n) : random.nextInt(2 * n));
            for (int j = 0; j < n; j++) {
                int w = j == 1 ? terms.get(0).abs().intValueExact() : 1 + random.nextInt(5);
                var a = BigInteger.valueOf(r == 0 ? -w : w);
                terms.put(j, a);
                b = b.add(a.multiply(lo[j]));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, b));
        }
        Collections.shuffle(rows, random);
        boolean feasible = false;
        for (int mask = 0; mask < 1 << n; mask++) {
            var x = lo.clone();
            for (int j = 0; j < n; j++) if ((mask & (1 << j)) != 0) x[j] = hi[j];
            if (valid(rows, x)) { feasible = true; break; }
        }
        var b = budget();
        try (var search = new CountPacking(rows, lo, hi, b)) {
            while (!search.step()) if (search.counts() != null) throw new AssertionError("partial point");
            var x = search.counts();
            if (feasible != (x != null)) throw new AssertionError("face " + example);
            if (x != null) {
                if (!valid(rows, x)) throw new AssertionError("unverified rows");
                for (int j = 0; j < n; j++)
                    if (!x[j].equals(lo[j]) && !x[j].equals(hi[j])) throw new AssertionError("shifted domain");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("packing ownership");
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] x) {
        for (var r : rows) {
            var lhs = BigInteger.ZERO;
            for (var e : r.terms().entrySet()) lhs = lhs.add(e.getValue().multiply(x[e.getKey()]));
            if (lhs.compareTo(r.upper()) > 0) return false;
        }
        return true;
    }

    private static void wide() {
        int n = 270;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, BigInteger.TWO);
        var in = new LinkedHashMap<Integer, BigInteger>();
        var out = new LinkedHashMap<Integer, BigInteger>();
        var weight = BigInteger.ONE.shiftLeft(80);
        for (int j = 0; j < n; j++) {
            hi[j] = j % 3 == 0 ? null : BigInteger.valueOf(3);
            in.put(j, weight.add(BigInteger.ONE));
            out.put(j, weight.negate());
        }
        var rows = List.of(new ExactLinearProgram.Constraint(in,
                weight.add(BigInteger.ONE).multiply(BigInteger.valueOf(3 * n - 1))),
                new ExactLinearProgram.Constraint(out, weight.multiply(BigInteger.valueOf(1 - 3 * n))));
        var b = budget();
        try (var s = new CountPacking(rows, lo, hi, b)) {
            while (!s.step()) {}
            if (s.counts() == null || !valid(rows, s.counts())) throw new AssertionError("equal columns");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("wide ownership");
        try (var s = new CountPacking(rows, lo, hi, b)) {
            if (s.step() || b.reservedBytes() == 0) throw new AssertionError("row cursor");
            b.cancel();
            try { s.step(); throw new AssertionError("missed cancellation"); }
            catch (CancellationException expected) { }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cancellation leak");
    }

    private static void sourceFaces() {
        final int n = 13;
        var in = new LinkedHashMap<Integer, BigInteger>();
        var out = new LinkedHashMap<Integer, BigInteger>();
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        for (int j = 0; j < n; j++) {
            lo[j] = BigInteger.ZERO;
            hi[j] = BigInteger.valueOf(3);
            in.put(j, BigInteger.ONE);
            out.put(j, BigInteger.ONE.negate());
        }
        var rows = List.of(new ExactLinearProgram.Constraint(in, BigInteger.valueOf(7)),
                new ExactLinearProgram.Constraint(out, BigInteger.valueOf(-6)));
        var b = budget();
        try (var s = new CountQuickSolve.SourceFaces(rows, lo, hi, b)) {
            while (!s.step()) {}
            if (s.counts() == null || !valid(rows, s.counts())) throw new AssertionError("wide source face");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("source ownership");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 8L << 20, () -> false, System::nanoTime);
    }
}
