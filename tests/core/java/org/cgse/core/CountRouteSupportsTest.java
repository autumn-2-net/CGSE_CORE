// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import org.cgse.core.ExactLinearProgram.Constraint;
import static java.math.BigInteger.*;

public final class CountRouteSupportsTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    // The independent oracle lists the concrete values for one material.
    private static boolean enumerate(int j, int[] a, int b, int[] mask, int[] legal) {
        if (j == a.length) return b == 0;
        boolean feasible = false;
        for (int left = mask[j]; left != 0; left &= left - 1) {
            int x = Integer.numberOfTrailingZeros(left);
            if (enumerate(j + 1, a, b - a[j] * x, mask, legal)) {
                legal[j] |= 1 << x;
                feasible = true;
            }
        }
        return feasible;
    }

    private static void supports() {
        var random = new Random(267991);
        var budget = new PlanningBudget(0, 100_000_000, () -> false);
        var layers = new long[8][128];
        var scratch = new long[128];
        for (int trial = 0; trial < 2400; trial++) {
            int n = 1 + random.nextInt(6);
            int[] ids = new int[n], a = new int[n], mask = new int[n], expected = new int[n];
            int rhs = 0;
            for (int j = 0; j < n; j++) {
                ids[j] = j;
                a[j] = (random.nextBoolean() ? 1 : -1) * (1 + random.nextInt(39));
                int span = trial % 2 == 0 ? 32 : 5;
                int fixed = random.nextInt(span);
                mask[j] = 1 << fixed;
                rhs += a[j] * fixed;
                for (int h = random.nextInt(5); h > 0; h--) mask[j] |= 1 << random.nextInt(span);
            }
            if (trial % 3 == 0) rhs += random.nextInt(17) - 8;
            boolean found = enumerate(0, a, rhs, mask, expected);
            int[] before = mask.clone();
            int result = CountMessagePaths.tight(ids, a, rhs, mask, layers, scratch, budget);
            if (!found)
                check(result < 0);
            else {
                check(Arrays.equals(mask, expected));
                check(result == (Arrays.equals(expected, before) ? 0 : 1));
                check(CountMessagePaths.tight(ids, a, rhs, mask, layers, scratch, budget) == 0);
            }
        }
    }

    private static Constraint row(int limit, int... pairs) {
        var t = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < pairs.length; i += 2) t.put(pairs[i], valueOf(pairs[i + 1]));
        return new Constraint(t, valueOf(limit));
    }

    private static final List<Constraint> ROWS = List.of(row(4, 0, 11, 1, -19, 2, 8, 5, 1),
            row(-5, 0, -11, 1, 19, 3, -7, 4, 4), row(1, 2, -8, 3, 7, 4, -4, 5, -1), row(10, 1, -2, 4, 5));
    private static final BigInteger[] LO = {valueOf(-4), valueOf(-4), ZERO, ZERO, ZERO, ONE};
    private static final BigInteger[] HI = {valueOf(8), valueOf(8), valueOf(5), valueOf(9), valueOf(6), ONE};
    private static final BitSet TIGHT = BitSet.valueOf(new long[] {7});

    private static long solve(long quantum, ExecutorService executor) throws Exception {
        var b = new PlanningBudget(0, 1000000, () -> false);
        var lower = LO.clone();
        var prices = (BitSet) TIGHT.clone();
        var rows = new ArrayList<>(ROWS);
        try (var a = CountRouteSupports.open(rows, prices, lower, HI, b, 500000, quantum)) {
            check(a != null);
            rows.clear();
            lower[0] = TEN;
            prices.clear();
            int i = 0, charges = 0;
            while (true) {
                boolean done = executor != null && (i++ & 1) == 0 ? executor.submit(a::step).get() : a.step();
                if (done && !a.paused()) break;
                check(a.counts() == null);
                if (a.paused()) a.resume(quantum);
                b.charge(1);
                check(++charges < 100000);
            }
            check(a.work() + charges == b.searchWork());
            var point = a.counts();
            check(point != null);
            for (int j = 0; j < point.length; j++)
                check(point[j].compareTo(LO[j]) >= 0 && point[j].compareTo(HI[j]) <= 0);
            for (int k = 0; k < ROWS.size(); k++) {
                var r = ROWS.get(k);
                var sum = ZERO;
                for (var e : r.terms().entrySet()) sum = sum.add(e.getValue().multiply(point[e.getKey()]));
                check(sum.compareTo(r.upper()) <= 0);
                if (TIGHT.get(k)) check(sum.equals(r.upper()));
            }
            return a.work();
        } finally {
            check(b.reservedBytes() == 0);
        }
    }

    private static void interruption() {
        var b = new PlanningBudget(0, 100000, () -> false);
        var missing = HI.clone();
        missing[0] = null;
        check(CountRouteSupports.open(ROWS, TIGHT, LO, missing, b, 99000, 1) == null);
        missing[0] = valueOf(28);
        check(CountRouteSupports.open(ROWS, TIGHT, LO, missing, b, 99000, 1) == null);
        var small = new PlanningBudget(0, 100000, 512, () -> false, System::nanoTime);
        check(CountRouteSupports.open(ROWS, TIGHT, LO, HI, small, 99000, 1) == null);
        check(small.reservedBytes() == 0);
        try (var a = CountRouteSupports.open(ROWS, TIGHT, LO, HI, b, 99000, 1)) {
            while (!a.step()) {
            }
            check(a.paused());
            b.cancel();
            try {
                a.resume(1);
                throw new AssertionError();
            } catch (CancellationException expected) {
                check(b.reservedBytes() == 0 && a.counts() == null);
            }
        }
        for (int limit = 1; limit <= 1500; limit += 17) {
            var local = new PlanningBudget(0, 100000, () -> false);
            try (var a = CountRouteSupports.open(ROWS, TIGHT, LO, HI, local, limit, 8)) {
                if (a != null) {
                    for (;;) {
                        if (!a.step()) continue;
                        if (!a.paused()) break;
                        a.resume(8);
                    }
                    check(a.counts() == null || a.counts().length == LO.length);
                }
            }
            check(local.reservedBytes() == 0);
        }
    }

    public static void main(String[] args) throws Exception {
        supports();
        var e = Executors.newSingleThreadExecutor();
        try {
            long first = solve(1, e);
            check(first == solve(65536, null));
        } finally {
            e.shutdownNow();
        }
        interruption();
    }
}
