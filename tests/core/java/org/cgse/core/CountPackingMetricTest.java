// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.Random;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Compare incremental losses to a fresh squared norm and the result to the original stock. */
public final class CountPackingMetricTest {
    private static final int N = 72, M = 7;

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    // The first half forms the parent. In the positive case any exchange wins.
    // Otherwise each load is divisible by four. Even exhausting the parent's
    // rounded-down stock on every row falls short, but the LP has slack.
    private static CountPackingStructure fixture(PlanningBudget b, boolean positive) {
        var lo = new BigInteger[N];
        var hi = new BigInteger[N];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var random = new Random(514857);
        var rows = new ArrayList<Constraint>();
        var goal = new int[N];
        int demand = 0;
        for (int r = 0; r < M; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            int stock = 0;
            for (int j = 0; j < N; j++) {
                int cost = 4 * (1 + random.nextInt(20));
                terms.put(j, valueOf(cost));
                goal[j] += cost;
                if (j < N / 2) stock += cost;
            }
            demand += stock;
            rows.add(new Constraint(terms, valueOf(stock + (positive ? 80 : 1))));
        }
        var output = new LinkedHashMap<Integer, BigInteger>();
        for (int j = 0; j < N; j++)
            output.put(j, valueOf(positive ? (j < N / 2 ? -5 : -7) : -goal[j]));
        rows.add(new Constraint(output, valueOf(positive ? -5 * N / 2 - 1 : -demand - 1)));
        var shape = new CountModelViews.Shape(N, (long) rows.size() * N, 3, N, false);
        var view = new CountModelViews.View("walk", rows, lo, hi, shape, null, CountModelViews.Semantics.EQUIVALENT, null);
        return CountPackingChecks.structure(view, new CountModelViews.Domains(lo, hi, 0), b);
    }

    private static long exercise(int mode) throws Exception {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 6_000_000L, 16L << 20, stop::get, System::nanoTime);
        var worker = Executors.newSingleThreadExecutor();
        try (var s = fixture(b, mode == 1)) {
            var lp = new CountPackingCore.Relaxation(s.matrix, s.rhs, s.profit, b);
            while (!lp.done) check(lp.step(), "LP");
            int[] identity = new int[N];
            long[][] load = new long[N][M];
            for (int j = 0; j < N; j++) {
                identity[j] = j;
                for (int r = 0; r < M; r++) load[j][r] = s.matrix[r][j];
            }
            try (var p = CountPackingPopulation.create(s, lp, identity, b)) {
                var a = p.new Member();
                System.arraycopy(s.rhs, 0, a.free, 0, M);
                for (int j = 0; j < N / 2; j++) {
                    a.bits[j >>> 6] |= 1L << j;
                    a.gain += s.profit[j];
                    for (int r = 0; r < M; r++) a.free[r] -= load[j][r];
                }
                var parents = new CountPackingPopulation.Member[mode == 1 ? 2 : 300];
                Arrays.fill(parents, a);
                try (var layout = CountPackingLayout.create(parents, load, s.profit, s.target, identity,
                        identity, new CountPackingVolume.Prior(lp, identity), b)) {
                    while (!layout.advance()) {}
                    try (var pairs = CountPackingPairs.create(b, load, s.profit, s.target,
                            layout.rank, layout.scale, layout.radius, a.bits.length)) {
                        check(pairs != null, "shared basis unavailable to independent exchange");
                    }
                    try (var walk = CountPackingWalk.create(layout)) {
                        check(walk.prepareMetric() && !walk.prepareMetric(), "repeated metric handoff");
                        if (mode == 2) {
                            long blocked = b.availableBytes();
                            b.reserve(blocked);
                            try {
                                check(walk.advance(), "unpaid matrix");
                            } finally {
                                b.release(blocked);
                            }
                            return 0;
                        }
                        // Follow the live worker handoff independently of the
                        // metric's internal phase and its distance block size.
                        for (int visit = 0; visit < 300; ++visit) {
                            boolean done = mode == 3 && (visit & 1) != 0
                                    ? worker.submit(() -> CountFrontierChecks.visit(b, N, walk::advance)).get()
                                    : CountFrontierChecks.visit(b, N, walk::advance);
                            if (done) {
                                var out = p.new Member();
                                check(mode == 1 && walk.supply(out), "bad endpoint");
                                var x = new BigInteger[N];
                                for (int j = 0; j < N; j++) x[j] = valueOf(out.bits[j >>> 6] >>> (j & 63) & 1);
                                check(s.accepts(x), "invalid exchange");
                                return 0;
                            }
                        }
                        check(mode != 1, "missed improving move");
                        stop.set(true);
                        try {
                            walk.advance();
                            throw new AssertionError("ignored cancellation");
                        } catch (java.util.concurrent.CancellationException expected) {
                            return b.searchWork();
                        }
                    }
                }
            }
        } finally {
            worker.shutdownNow();
            check(b.reservedBytes() == 0, "leak");
        }
    }

    /** Compare every ranked pair with a direct change in the objective.
     * Supply fresh gradients from positive and negative stock, then make
     * several changes before rebuilding them. Also cross the 64-column
     * block boundary, where the last gradient update used to be implicit. */
    private static void compare(int size) {
        var b = new PlanningBudget(0, 6_000_000L, 16L << 20, () -> false, System::nanoTime);
        try (var s = fixture(b, false)) {
            var order = new Integer[size];
            var columns = new double[size][M + 1];
            var rates = new double[M + 1];
            var weight = new double[M + 1];
            var pressure = new double[M + 1];
            var stock = new double[M + 1];
            var aim = new double[M + 1];
            var random = new Random(514857L + size);
            for (int i = 0; i < size; ++i) {
                order[i] = size - 1 - i;
                for (int r = 0; r <= M; ++r)
                    columns[i][r] = r == M ? -s.profit[i] / 128. : s.matrix[r][i] / 17.;
            }
            for (int r = 0; r <= M; r++) {
                stock[r] = random.nextDouble() * 10 - 5;
                rates[r] = (1 + r / 3.) / 3;
                weight[r] = 1. / 300 + Math.max(0., 1.5 * rates[r] - .5);
            }
            var metric = new CountPackingWalk.Metric(order, columns, size, 300, rates, 17., 21., b);
            while (!metric.build()) {}
            metric.restart();
            int changes = 0;
            for (int round = 0; round < 300; ++round) {
                if (metric.due()) {
                    for (int r = 0; r <= M; ++r) {
                        pressure[r] = -stock[r];
                        double mean = r == M ? 0 : Math.min(2., 21. / (17. * rates[r]));
                        double floor = Math.max(.5 * mean, stock[r]);
                        aim[r] = floor + .5 * (floor - stock[r]) + .8 * (mean - floor);
                    }
                    metric.refresh(pressure);
                    while (!metric.rebase(pressure)) {}
                } else changes++;
                for (int i = 0; i < size; ++i) for (int j = 0; j < size; ++j) {
                    double diff = 0;
                    for (int r = 0; r <= M; r++) {
                        double step = columns[order[i]][r] - columns[order[j]][r];
                        diff += weight[r] * step * (2 * (stock[r] - aim[r]) + step);
                    }
                    check(Math.abs(metric.loss(i, j) - diff) < 1.e-8 * (1 + Math.abs(diff)), "Stale exchange score");
                }
                int i = random.nextInt(size), j = (i + 1 + random.nextInt(size - 1)) % size;
                metric.exchange(i, j);
                for (int r = 0; r <= M; ++r) stock[r] += columns[order[i]][r] - columns[order[j]][r];
            }
            check(changes > 0, "No retained exchange scores examined");
        }
        check(b.reservedBytes() == 0, "Distance test leaked");
    }

    public static void main(String[] args) throws Exception {
        for (int n : new int[]{2, 7, 63, 64, 65, N}) compare(n);
        exercise(1);
        exercise(2);
        check(exercise(0) == exercise(3), "worker-dependent charges");
    }
}
