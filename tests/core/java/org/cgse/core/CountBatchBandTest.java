// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.cgse.core.ExactLinearProgram.Constraint;
import static java.math.BigInteger.*;

public final class CountBatchBandTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static Constraint row(BigInteger[] origin, int rhs, int... coefficients) {
        var map = new LinkedHashMap<Integer, BigInteger>();
        var upper = valueOf(rhs);
        for (int j = 0; j < coefficients.length; j++)
            if (coefficients[j] != 0) {
                var a = valueOf(coefficients[j]);
                map.put(j, a);
                upper = upper.add(a.multiply(origin[j]));
            }
        return new Constraint(map, upper);
    }

    // In the common window [1,2], each of the last three batch counts
    // must be 1. The first three pair sums must then all be 3. They
    // pass single-row filtering, but there is no integer triangle.
    // Unrestricted, x=z, y=3-x, 2x+3t=6 and x<=y force x=z=0.
    private static int triangle(BigInteger base, boolean separate, long slice, int stop) {
        BigInteger[] lo = new BigInteger[6];
        Arrays.fill(lo, base);
        if (separate) lo[4] = ONE.shiftLeft(160);
        BigInteger[] hi = lo.clone();
        for (int i = 0; i < lo.length; i++) hi[i] = lo[i].add(valueOf(9));
        var rows = List.of(row(lo, 3, 1, 1), row(lo, 3, 0, 1, 1), row(lo, 6, 1, 0, 1, 3), row(lo, 6, 1, 0, 1, 0, 3),
                row(lo, 6, 1, 0, 1, 0, 0, 3), row(lo, 0, 1, -1));
        var exact = new BitSet();
        exact.set(0, 5);
        var budget = new PlanningBudget(0, 500000, () -> false);
        int steps = 0;
        try (var route = CountRouteSupports.open(rows, exact, lo, hi, budget, 300000, slice)) {
            check(route != null);
            for (;;) {
                if (steps++ == stop) budget.cancel();
                if (route.paused()) route.resume(slice);
                if (!route.step() || route.paused()) continue;
                check(stop < 0 && route.counts() != null);
                int[] physical = {0, 3, 0, 2, 2, 2};
                for (int i = 0; i < physical.length; i++)
                    check(route.counts()[i].equals(lo[i].add(valueOf(physical[i]))));
                break;
            }
        } catch (CancellationException cancelled) {
            check(stop >= 0 && steps == stop + 1);
        }
        check(budget.reservedBytes() == 0);
        return steps;
    }

    // Solve the untranslated small instance independently and compare
    // the proposed span with the span of every feasible integer point.
    private static void intervals() {
        var rng = new Random(869403);
        var budget = new PlanningBudget(0, 5000000, () -> false);
        int seen = 0;
        for (int trial = 0; trial < 1000; trial++) {
            int n = 2 + rng.nextInt(4), m = 1 + rng.nextInt(4);
            int[] width = new int[n], id = new int[n], offset = new int[n];
            var base = ONE.shiftLeft(130).negate();
            var lo = new BigInteger[n];
            int volume = 1;
            for (int j = 0; j < n; j++) {
                id[j] = j;
                offset[j] = rng.nextInt(4);
                lo[j] = base.add(valueOf(offset[j]));
                width[j] = rng.nextInt(5) + 1;
                volume *= width[j] + 1;
            }
            var band = new CountBatchBand(width, budget);
            check(band.align(lo));
            int[] b = new int[m];
            int[][] a = new int[m][n];
            for (int i = 0; i < m; i++) {
                b[i] = rng.nextInt(31) - 15;
                for (int j = 0; j < n; j++) a[i][j] = rng.nextInt(9) - 4;
                band.project(id, a[i], b[i], i == 0);
            }
            if (!band.choose(false)) continue;
            int low = Integer.MAX_VALUE, high = Integer.MIN_VALUE;
            for (int j = 0; j < n; j++) {
                int mask = band.restrict(j);
                check(mask != 0 && (mask >>> (width[j] + 1)) == 0);
                low = Math.min(low, offset[j] + Integer.numberOfTrailingZeros(mask));
                high = Math.max(high, offset[j] + 31 - Integer.numberOfLeadingZeros(mask));
            }
            for (int j = 0; j < n; j++)
                for (int v = 0; v <= width[j]; v++)
                    check(((band.restrict(j) >>> v & 1) != 0) ==
                            (offset[j] + v >= low && offset[j] + v <= high));
            int[] x = new int[n];
            for (int code = 0; code < volume; code++) {
                int p = Integer.MAX_VALUE, q = Integer.MIN_VALUE, z = code;
                for (int j = 0; j < n; j++) {
                    x[j] = z % (width[j] + 1);
                    z /= width[j] + 1;
                    p = Math.min(p, offset[j] + x[j]);
                    q = Math.max(q, offset[j] + x[j]);
                }
                boolean legal = true;
                for (int i = 0; i < m; i++) {
                    int sum = 0;
                    for (int j = 0; j < n; j++) sum += x[j] * a[i][j];
                    if (sum > b[i] || i == 0 && sum != b[i]) legal = false;
                }
                if (legal) {
                    check(high - low <= q - p);
                    seen++;
                }
            }
        }
        check(seen > 0);
        var full = new CountBatchBand(new int[] {31, 31}, budget);
        check(full.align(new BigInteger[] {ZERO, ZERO}));
        full.project(new int[] {0, 1}, new int[] {1, 1}, 62, true);
        check(full.choose(false) && full.restrict(0) == Integer.MIN_VALUE);

        // Three odd pair sums cannot hold at once. A conflict in the
        // first window only removes its subsets; a wider one may follow.
        var odd = new CountBatchBand(new int[] {31, 31, 31}, budget);
        check(odd.align(new BigInteger[] {ZERO, ZERO, ZERO}));
        for (int i = 0; i < 3; i++)
            odd.project(new int[] {i, (i + 1) % 3}, new int[] {1, 1}, 61, true);
        check(odd.choose(false));
        int previous = odd.restrict(0);
        check(previous == (3 << 30));
        while (odd.choose(true)) {
            int next = odd.restrict(0);
            check((next & ~previous) != 0);
            previous = next;
        }
    }

    public static void main(String[] args) {
        intervals();
        int steps = triangle(ZERO, false, 1, -1);
        for (int i = 0; i < steps; i++) triangle(ZERO, false, 1, i);
        triangle(ONE.shiftLeft(161).negate(), false, 100000, -1);
        triangle(valueOf(-3), true, 7, -1);
    }
}
