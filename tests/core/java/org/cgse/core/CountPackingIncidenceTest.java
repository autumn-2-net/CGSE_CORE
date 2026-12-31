// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Random;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** The ranking pass reads packed parents, but exports votes in the original coordinates. */
public final class CountPackingIncidenceTest {
    private static final int N = 72, M = 7;

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    private static CountPackingStructure fixture(PlanningBudget b) {
        var lo = new BigInteger[N];
        var hi = new BigInteger[N];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var random = new Random(518473);
        var rows = new ArrayList<Constraint>();
        for (int r = 0; r < M; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            int stock = 0;
            for (int j = 0; j < N; j++) {
                int cost = 1 + random.nextInt(20);
                terms.put(j, valueOf(cost));
                if (j < N / 2) stock += cost;
            }
            rows.add(new Constraint(terms, valueOf(stock + 20)));
        }
        var output = new LinkedHashMap<Integer, BigInteger>();
        for (int j = 0; j < N; j++) output.put(j, valueOf(j < N / 2 ? -5 : -7));
        rows.add(new Constraint(output, valueOf(-5 * N / 2 - 1)));
        var shape = new CountModelViews.Shape(N, (long) rows.size() * N, 3, N, false);
        var view = new CountModelViews.View("votes", rows, lo, hi, shape, null, CountModelViews.Semantics.EQUIVALENT, null);
        return CountPackingChecks.structure(view, new CountModelViews.Domains(lo, hi, 0), b);
    }

    public static void main(String[] args) {
        var b = new PlanningBudget(0, 6_000_000L, 16L << 20, () -> false, System::nanoTime);
        try (var s = fixture(b)) {
            var lp = new CountPackingCore.Relaxation(s.matrix, s.rhs, s.profit, b);
            while (!lp.done) check(lp.step(), "LP");
            int[] columns = new int[N], ranked = new int[N], expected = new int[N];
            long[][] load = new long[N][M];
            long[] gains = new long[N];
            for (int j = 0; j < N; j++) {
                int idx = columns[j] = N - 1 - j;
                ranked[j] = j;
                gains[j] = s.profit[idx];
                for (int r = 0; r < M; r++) load[j][r] = s.matrix[r][idx];
            }
            try (var p = CountPackingPopulation.create(s, lp, ranked, b)) {
                var voters = new CountPackingPopulation.Member[11];
                for (int i = 0; i < voters.length - 1; i++) {
                    var x = voters[i] = p.new Member();
                    System.arraycopy(s.rhs, 0, x.free, 0, M);
                    for (int j = i; j < N; j += 10 + i) {
                        x.bits[j >>> 6] |= 1L << j;
                        expected[columns[j]]++;
                        x.gain += gains[j];
                        for (int r = 0; r < M; r++) x.free[r] -= load[j][r];
                    }
                    check(x.feasible() && x.gain < s.target, "parent");
                }
                try (var layout = CountPackingLayout.create(Arrays.copyOf(voters, 10), load, gains, s.target,
                        columns, ranked, new CountPackingVolume.Prior(lp, ranked), b)) {
                    check(!layout.ready(), "premature publication");
                    try (var ignored = CountPackingWalk.create(layout)) {
                        throw new AssertionError("early reader");
                    } catch (IllegalArgumentException expectedFailure) {}
                    while (!layout.advance()) {}
                    check(layout.size == 10 && Arrays.equals(layout.incidence, expected), "coordinate map");
                    try (var walk = CountPackingWalk.create(layout)) {
                        check(walk.prepareMetric(), "ranking");
                    }
                }
            }
        }
        check(b.reservedBytes() == 0, "leak");
    }
}
