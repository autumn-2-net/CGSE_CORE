// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;
import org.cgse.core.ExactLinearProgram.Constraint;

public final class CountRouteFlowTest {
    static void ok(boolean b) {
        if (!b) throw new AssertionError();
    }
    static boolean legal(BigInteger[] x, List<Constraint> rows, BitSet exact) {
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            BigInteger sum = ZERO;
            for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(x[e.getKey()]));
            if (sum.compareTo(row.upper()) > 0 || exact.get(i) && !sum.equals(row.upper())) return false;
        }
        return true;
    }
    static boolean oracle(
            int i, BigInteger[] x, BigInteger[] lo, BigInteger[] hi, List<Constraint> rows, BitSet exact) {
        if (i == x.length) return legal(x, rows, exact);
        for (BigInteger a = lo[i]; a.compareTo(hi[i]) <= 0; a = a.add(ONE)) {
            x[i] = a;
            if (oracle(i + 1, x, lo, hi, rows, exact)) return true;
        }
        return false;
    }

    static void check(Random r, int index) {
        int n = 4 + r.nextInt(3), m = 2 + r.nextInt(2);
        var x = new BigInteger[n];
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            int w = 1 + r.nextInt(3);
            lo[i] = valueOf(r.nextInt(9) - 4);
            hi[i] = lo[i].add(valueOf(w));
            x[i] = lo[i].add(valueOf(r.nextInt(w + 1)));
        }
        var rows = new ArrayList<Constraint>();
        var exact = new BitSet();
        for (int i = 0; i < m + 2; i++) {
            var c = new LinkedHashMap<Integer, BigInteger>();
            BigInteger rhs = ZERO;
            for (int j = 0; j < n; j++) {
                if (r.nextInt(5) == 0) continue;
                int a = (r.nextBoolean() ? 1 : -1) * (1 + r.nextInt(94));
                c.put(j, valueOf(a));
                rhs = rhs.add(valueOf(a).multiply(x[j]));
            }
            if (i < m)
                exact.set(i);
            else
                rhs = rhs.add(valueOf(r.nextInt(32)));
            if (i == 0 && index % 3 == 0) rhs = rhs.add(ONE);
            rows.add(new Constraint(c, rhs));
        }
        boolean exists = oracle(0, x, lo, hi, rows, exact);
        if (index % 2 == 0) {
            // A fixed term coprime to the free terms cannot help set the unit.
            // The residual inequality can be negative and between two multiples.
            var unit = ONE.shiftLeft(117).multiply(valueOf(31));
            lo = Arrays.copyOf(lo, n + 1);
            hi = Arrays.copyOf(hi, n + 1);
            lo[n] = hi[n] = unit.add(valueOf(37));
            for (int i = 0; i < rows.size(); i++) {
                var row = rows.get(i);
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (var e : row.terms().entrySet()) terms.put(e.getKey(), e.getValue().multiply(unit));
                terms.put(n, ONE);
                var bound = row.upper().multiply(unit).add(lo[n]);
                if (!exact.get(i)) bound = bound.add(unit.subtract(ONE));
                rows.set(i, new Constraint(terms, bound));
            }
            n++;
        }
        for (int step = 0; step < 2; step++) {
            long mem = step == 0 ? 4L << 20 : 7000;
            var b = new PlanningBudget(0, 300000, mem, () -> false, System::nanoTime);
            try (var a = CountRouteSupports.open(rows, exact, lo, hi, b, 250000, 1)) {
                if (a == null) {
                    ok(step == 1);
                    continue;
                }
                do {
                    if (a.paused()) a.resume(1 + r.nextInt(64));
                    while (!a.step()) {
                    }
                } while (a.paused());
                if (step == 0) ok(exists == (a.counts() != null));
                if (a.counts() != null) {
                    ok(exists && legal(a.counts(), rows, exact));
                    for (int j = 0; j < n; j++)
                        ok(a.counts()[j].compareTo(lo[j]) >= 0 && a.counts()[j].compareTo(hi[j]) <= 0);
                }
            }
            ok(b.reservedBytes() == 0);
        }
    }

    // Two inputs with a wide balance and a long row with small amounts
    // can share the forward and backward buffers even in a small arena.
    private static void layers() {
        int n = 80;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var total = new LinkedHashMap<Integer, BigInteger>();
        for (int j = 0; j < n; j++) total.put(j, ONE);
        var rows = List.of(new Constraint(Map.of(0, valueOf(100003), 1, valueOf(100007)), valueOf(100003)),
                new Constraint(total, valueOf(40)));
        var exact = BitSet.valueOf(new long[] {3});
        var b = new PlanningBudget(0, 2_000_000, 160L << 10, () -> false, System::nanoTime);
        try (var a = CountRouteSupports.open(rows, exact, lo, hi, b, 1_500_000, 1_500_000)) {
            ok(a != null);
            while (!a.step()) {
            }
            ok(!a.paused() && a.counts() != null && legal(a.counts(), rows, exact));
            ok(a.counts()[0].equals(ONE) && a.counts()[1].equals(ZERO));
        }
        ok(b.reservedBytes() == 0);
    }

    public static void main(String[] args) {
        var r = new Random(6288421);
        for (int i = 0; i < 560; i++) check(r, i);
        layers();
    }
}
