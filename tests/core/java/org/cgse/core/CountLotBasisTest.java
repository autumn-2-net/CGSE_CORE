// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.*;

public final class CountLotBasisTest {
    private static boolean check(long[][] equations, long[] values) {
        int n = equations[0].length;
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 16L << 20, () -> false, System::nanoTime, true);
        try (var basis = CountLotBasis.create(n, (long) n * equations.length, budget)) {
            if (basis == null) throw new AssertionError();
            for (int i = 0; i < equations.length; i++) {
                basis.begin(valueOf(values[i]));
                for (int j = 0; j < n; j++) if (equations[i][j] != 0)
                    basis.term(j, valueOf(equations[i][j]));
                while (!basis.insert()) {}
                if (basis.failed()) return false;
            }
            basis.solve(false);
            while (!basis.step()) {}
            if (basis.failed()) return false;
            for (int i = 0; i < equations.length; i++) {
                var sum = ZERO;
                for (int j = 0; j < n; j++) {
                    if (basis.count(j).signum() < 0) throw new AssertionError("negative count");
                    sum = sum.add(valueOf(equations[i][j]).multiply(basis.count(j)));
                }
                if (!sum.equals(valueOf(values[i]))) throw new AssertionError("row " + i);
            }
            return true;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("live workspace");
        }
    }

    // One free coordinate t. The final equality bounds t by cap, so
    // exhaustive enumeration is an independent oracle, even for UNSAT.
    private static void oneFreeColumn() {
        var rng = new Random(765143);
        for (int trial = 0; trial < 2048; trial++) {
            int n = 3 + rng.nextInt(7);
            long[][] a = new long[n - 1][n];
            long[] b = new long[n - 1];
            int cap = rng.nextInt(41), known = rng.nextInt(cap + 1);
            for (int j = 0; j < n - 2; j++) {
                a[j][j] = (1 + rng.nextInt(11)) * (rng.nextBoolean() ? 1 : -1);
                a[j][n - 1] = rng.nextInt(31) - 15;
                b[j] = trial % 2 == 0 ? a[j][j] * rng.nextInt(40) + a[j][n - 1] * known : rng.nextInt(120) - 60;
            }
            a[n - 2][n - 2] = a[n - 2][n - 1] = 1;
            b[n - 2] = cap;
            boolean possible = false;
            for (int t = 0; t <= cap; t++) {
                boolean fits = true;
                for (int i = 0; i < n - 2; i++) {
                    long r = b[i] - a[i][n - 1] * t;
                    if (r % a[i][i] != 0 || r / a[i][i] < 0) fits = false;
                }
                possible |= fits;
            }
            if (check(a, b) != possible) throw new AssertionError("line " + trial);
        }
        if (!check(new long[][]{{1, 7, 0, 0}, {0, 2, 5, 0}, {0, 1, 0, 1}}, new long[]{32, 23, 6}) ||
                !check(new long[][]{{Long.MAX_VALUE, 1}}, new long[]{Long.MAX_VALUE - 1}) ||
                !check(new long[][]{{Long.MIN_VALUE, 1}}, new long[]{5}) ||
                !check(new long[][]{{1, -1, 0}, {0, 0, 7}}, new long[]{-10, 21}) ||
                check(new long[][]{{2, 4}}, new long[]{11}) ||
                check(new long[][]{{-1, -1}}, new long[]{1}))
            throw new AssertionError("line boundaries");
    }

    public static void main(String[] args) {
        oneFreeColumn();
        var rng = new Random(472673);
        int solved = 0;
        for (int t = 0; t < 1024; t++) {
            int n = rng.nextInt(10) + 1, m = n + rng.nextInt(8);
            int[] point = rng.ints(n, 0, 50).toArray();
            long[][] table = new long[m][n];
            long[] target = new long[m];
            for (int i = 0; i < m; i++) for (int j = 0; j < n; j++) {
                int coefficient = rng.nextInt(11) - 5;
                table[i][j] = coefficient;
                target[i] += coefficient * point[j];
            }
            if (check(table, target)) solved++;
        }
        long[][] a = new long[130][124];
        long[] b = new long[a.length];
        for (int i = 0; i < a.length; i++) {
            int c = i % a[0].length;
            a[i][c] = 1;
            b[i] = 1;
            if (c > 0) { a[i][c - 1] = -1; b[i] = 0; }
        }
        if (!check(a, b)) throw new AssertionError("sliced chain");
        b[b.length - 1]++;
        if (check(a, b)) throw new AssertionError("inconsistent last row");
        if (solved < 100) throw new AssertionError("candidate coverage " + solved);
        if (check(new long[][]{{2}}, new long[]{3}) ||
                check(new long[][]{{-2, 1}, {3, 2}}, new long[]{2, 1}))
            throw new AssertionError("accepted infeasible equations");
        // Exact solutions are 2^63 and (0, 0). The bounded kernel may decline
        // either case. Any accepted point must still pass the BigInteger replay.
        check(new long[][]{{-1}}, new long[]{Long.MIN_VALUE});
        check(new long[][]{{1, Long.MAX_VALUE}, {3, 1}}, new long[]{0, 0});
        System.out.println("CountLotBasisTest 1024 exact replay checks, proposed=" + solved);
    }
}
