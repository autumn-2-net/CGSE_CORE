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

    private static Object field(Object host, String name) throws ReflectiveOperationException {
        var field = host.getClass().getDeclaredField(name);
        field.setAccessible(true);
        return field.get(host);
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
                var parents = new CountPackingPopulation.Member[] { a, a };
                try (var walk = CountPackingWalk.create(parents, 2, load, s.profit, s.target, identity, identity,
                        new CountPackingVolume.Prior(lp, identity), b, b.remainingWork())) {
                    for (int j = 0; j < N + M + 2; j++) check(!walk.advance(b.remainingWork()), "setup");
                    try (var pairs = walk.takePairs()) {
                        check(walk.prepareMetric(), "no handoff");
                        check(walk.advance(1), "tiny grant");
                    }
                    if (mode == 2) {
                        long blocked = b.availableBytes();
                        b.reserve(blocked);
                        try {
                            check(walk.advance(b.remainingWork()), "unpaid matrix");
                        } finally {
                            b.release(blocked);
                        }
                        return 0;
                    }
                    int checks = 0;
                    var aim = new double[M + 1];
                    while (checks < 300) {
                        if (field(walk, "stage").toString().equals("SELECT")) {
                            compare(walk, s, aim);
                            checks++;
                        }
                        boolean done = mode == 3 && (checks & 1) != 0
                                ? worker.submit(() -> walk.advance(b.remainingWork())).get()
                                : walk.advance(b.remainingWork());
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
                        walk.advance(b.remainingWork());
                        throw new AssertionError("ignored cancellation");
                    } catch (java.util.concurrent.CancellationException expected) {
                        return b.searchWork();
                    }
                }
            }
        } finally {
            worker.shutdownNow();
            check(b.reservedBytes() == 0, "leak");
        }
    }

    private static void compare(CountPackingWalk walk, CountPackingStructure s, double[] aim)
            throws ReflectiveOperationException {
        var metric = field(walk, "metric");
        var rank = (Integer[]) field(walk, "rank");
        var g = (double[]) field(metric, "gradient");
        var weight = (double[]) field(metric, "weight");
        var distance = (double[][]) field(metric, "distance");
        var scale = (double[]) field(walk, "scale");
        var free = (long[]) field(walk, "slack");
        if ((int) field(metric, "changes") == 0) {
            var pressure = (double[]) field(walk, "pressure");
            for (int r = 0; r <= M; r++)
                aim[r] = free[r] * scale[r] - pressure[r] / (2 * weight[r]);
        }
        for (int i = 0; i < g.length; i++) {
            int j = (i + 1) % g.length;
            int a = rank[i], c = rank[j];
            double diff = 0;
            for (int r = 0; r <= M; r++) {
                double step = scale[r] * (r == M ? s.profit[c] - s.profit[a] : s.matrix[r][a] - s.matrix[r][c]);
                diff += weight[r] * step * (2 * (free[r] * scale[r] - aim[r]) + step);
            }
            double cached = g[i] - g[j] + distance[i][j];
            check(Math.abs(cached - diff) < 1.e-8 * (1 + Math.abs(diff)), "stale exchange score");
        }
    }

    public static void main(String[] args) throws Exception {
        exercise(1);
        exercise(2);
        check(exercise(0) == exercise(3), "worker-dependent charges");
    }
}
