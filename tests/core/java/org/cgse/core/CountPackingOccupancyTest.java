// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Comparator;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** The count of a physical partial packing is a hint, never a supply bound. */
public final class CountPackingOccupancyTest {
    private static final long MEMORY = 16L << 20;
    private static final long GRANT = 1_500_000L;
    private enum Mode { LOCAL, MIGRATE, PRESSURE, SHORT, CANCEL }
    private record Ledger(long work, long peak, int calls, boolean delivered) {}

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private record Model(long[][] a, long[] b, long[] c, long demand,
                         double[] x, double[] price, double[] loss, int[] rank) {
        long value(boolean[] support) {
            long[] free = b.clone();
            long made = 0;
            for (int j = 0; j < c.length; j++) if (support[j]) {
                for (int r = 0; r < b.length; r++) check((free[r] -= a[r][j]) >= 0, "overdraw");
                made += c[j];
            }
            return made;
        }
        long[] partial() {
            Integer[] order = new Integer[c.length];
            Arrays.setAll(order, i -> i);
            Arrays.sort(order, Comparator.comparingLong(i -> c[i]));
            long[] free = b.clone(), parent = new long[(c.length + 63) / 64];
            long total = 0;
            int taken = 0;
            for (int j : order) {
                // Include a partial snapshot captured before the whole pool is processed.
                if (x[0] == .25 && c.length > 32 && taken == c.length / 6) break;
                if (total + c[j] >= demand) continue;
                boolean fits = true;
                for (int r = 0; r < b.length; r++) if (a[r][j] > free[r]) fits = false;
                if (!fits) continue;
                parent[j / 64] |= 1L << j;
                total += c[j];
                taken++;
                for (int r = 0; r < b.length; r++) free[r] -= a[r][j];
            }
            check(total > 0 && total < demand, "invalid hint");
            return parent;
        }
    }

    private static void shuffle(int[] a, SplittableRandom random) {
        for (int j = a.length - 1; j > 0; j--) {
            int k = random.nextInt(j + 1), t = a[k];
            a[k] = a[j];
            a[j] = t;
        }
    }

    // Disjoint sets consume the same resources but have different columns.
    // Averaging all sets gives an optimal LP point. One extra column has
    // a reduced-cost loss equal to the entire acceptable gap.
    // For negative cases, reduce stock by a unit per row and make the same
    // adjustment to the average. Odd stocks and even loads waste m units.
    private static Model make(long seed, int k, int m, int groups, long unit, boolean feasible) {
        var rng = new SplittableRandom(seed);
        int n = k * groups - (groups == 2 ? 1 : 0);
        int[] ids = new int[n], rank = new int[n + 1], order = new int[k];
        long[] b = new long[m], c = new long[n + 1], weights = new long[k];
        long[][] a = new long[m][n + 1];
        double[] x = new double[n + 1], price = new double[m], loss = new double[n + 1];
        Arrays.setAll(ids, i -> i);
        Arrays.setAll(rank, i -> i);
        Arrays.setAll(order, i -> i);
        Arrays.fill(x, 0, n, 1. / groups);
        Arrays.fill(price, 1.);
        shuffle(ids, rng);
        long total = 0, gap = (m - 1) * unit;
        for (int r = 0; r < m; r++) {
            for (int i = 0; i < k; i++) {
                weights[i] = 2 * rng.nextInt(5, 26) * unit;
                b[r] += weights[i];
            }
            for (int start = 0; start < n; start += k) {
                shuffle(order, rng);
                for (int i = 0; i < k; i++) a[r][ids[Math.min(n - 1, start + i)]] += weights[order[i]];
            }
            if (!feasible) {
                a[r][0] -= groups * unit;
                b[r] -= unit;
            }
            a[r][n] = 24 * unit;
            for (int j = 0; j <= n; j++) c[j] += a[r][j];
            total += b[r];
        }
        c[n] -= gap;
        loss[n] = gap;
        var result = new Model(a, b, c, total - gap, x, price, loss, rank);
        if (feasible) {
            boolean[] receipt = new boolean[n + 1];
            for (int i = 0; i < k; i++) receipt[ids[i]] = true;
            check(result.value(receipt) == total, "invalid generator");
        }
        return result;
    }

    private static Ledger run(Model x, boolean feasible, Mode mode, ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0, GRANT, MEMORY, () -> false, System::nanoTime);
        int calls = 0;
        boolean delivered = false;
        long charged = 0, spent = -1;
        try (var q = CountPackingDiagram.create(x.a, x.b, x.c, x.demand, x.x, x.price,
                x.loss, x.rank, b)) {
            check(q != null, "setup");
            long[] hint = x.partial();
            q.observe(hint);
            Arrays.fill(hint, 0);
            boolean opened = false;
            for (;;) {
                boolean trigger = ++calls == 4;
                if (trigger && mode == Mode.PRESSURE) {
                    charged = MEMORY - b.reservedBytes() - 1;
                    check(b.tryReserve(charged), "pressure");
                }
                if (trigger && mode == Mode.CANCEL) b.cancel();
                long before = b.searchWork();
                if (trigger && mode == Mode.SHORT) {
                    spent = before;
                    CountPackingChecks.exhaust(b, q::advance);
                    check(q.result() == null, "unpaid endpoint");
                    break;
                }
                boolean done;
                try {
                    done = mode == Mode.MIGRATE && (calls & 1) == 0 ?
                            worker.submit(q::advance).get() : q.advance();
                    check(!trigger || mode != Mode.CANCEL, "ignored cancellation");
                } catch (CancellationException ex) {
                    check(trigger && mode == Mode.CANCEL, "unexpected cancellation");
                    break;
                }
                long cost = b.searchWork() - before;
                check(cost >= 0 && b.searchWork() <= GRANT, "overdraw");
                if (!done) {
                    check(cost > 0, "no progress");
                    continue;
                }
                if (!opened) {
                    opened = q.reopen(hint, x.rank);
                    if (opened) continue;
                }
                break;
            }
            boolean[] y = q.result();
            if (y != null) {
                check(feasible && x.value(y) >= x.demand, "physical replay");
                check(q.advance() && q.result() == y, "lost result");
                delivered = true;
            }
        } finally {
            if (charged > 0) b.release(charged);
        }
        long used = spent < 0 ? b.searchWork() : spent;
        check(b.reservedBytes() == 0 && used <= GRANT, "accounting");
        return new Ledger(used, b.peakBytes(), calls, delivered);
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        int hits = 0;
        try {
            for (int i = 0; i < 16; i++) {
                long seed = 0x2338a77bL + 0x75bb828dL * i;
                int k = 5 + i % 8, m = 7 + i % 9;
                long unit = (i & 1) == 0 ? 1 : 1L << 25;
                for (boolean feasible : new boolean[]{true, false}) {
                    var model = make(seed, k, m, i % 4 < 2 ? 4 : 2, unit, feasible);
                    var normal = run(model, feasible, Mode.LOCAL, worker);
                    if (normal.delivered) hits++;
                    if (i % 4 == 1 || i % 4 == 2) continue;
                    check(normal.equals(run(model, feasible, Mode.MIGRATE, worker)), "migration");
                    check(run(model, feasible, Mode.PRESSURE, worker).peak == MEMORY - 1, "memory refusal setup");
                    check(run(model, feasible, Mode.CANCEL, worker).calls == 4, "early cancellation");
                    check(run(model, feasible, Mode.SHORT, worker).work < normal.work, "global interruption");
                }
            }
            check(hits > 0, "no positive receipt");
            System.out.println("Observed " + hits + "/16 feasible, no false hits on 16 impossible companions");
        } finally {
            worker.shutdownNow();
        }
    }
}
