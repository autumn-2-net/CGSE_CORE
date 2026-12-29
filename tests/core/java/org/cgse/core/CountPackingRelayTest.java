// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** A price suggestion can only repair an order if the unscaled integer ledger agrees. */
public final class CountPackingRelayTest {
    private static final long MEMORY = 32L << 20;
    private static final long LIMIT = 10_000_000;

    private record Receipt(boolean opened, int steps, String bits, long work, long peak) {}
    private record Problem(long[][] use, long[] stock, long[] profit, double[] point, double[] price,
                           double[] gap, int[] rank, long[] different, int[] order) {
        long produce(boolean[] take) {
            long[] left = stock.clone();
            long gain = 0;
            for (int j = 0; j < take.length; j++) if (take[j]) {
                gain = Math.addExact(gain, profit[j]);
                for (int r = 0; r < left.length; r++) {
                    left[r] = Math.subtractExact(left[r], use[r][j]);
                    if (left[r] < 0) return -1;
                }
            }
            return gain;
        }

        long best() {
            boolean[] take = new boolean[profit.length];
            long best = 0;
            for (int i = 0; i < 1 << take.length; i++) {
                for (int j = 0; j < take.length; j++) take[j] = ((i >>> j) & 1) != 0;
                best = Math.max(best, produce(take));
            }
            return best;
        }

        long ceiling() {
            double maximum = 0;
            for (int j = 0; j < profit.length; j++) maximum += point[j] * profit[j];
            return (long) maximum;
        }
    }

    private static void check(boolean ok, String detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 32_000_000, MEMORY, () -> false, System::nanoTime);
    }

    private static Problem build(int n, int m, long seed, long unit) {
        var random = new Random(seed);
        long[] profit = new long[n], stock = new long[m];
        long[][] use = new long[m][n];
        for (int j = 0; j < n; j++) {
            profit[j] = (40 + random.nextInt(80)) * unit;
            for (int r = 0; r < m; r++) {
                use[r][j] = random.nextInt(80) * unit;
                stock[r] += use[r][j];
                profit[j] += use[r][j] / m;
            }
        }
        for (int r = 0; r < m; r++) stock[r] /= 2;
        var lp = new CountPackingCore.Relaxation(use, stock, profit, budget());
        while (!lp.done) check(lp.step(), "LP failed");
        double[] price = new double[m], gap = new double[n];
        for (int r = 0; r < m; r++) price[r] = Math.max(0., lp.price(r));
        Integer[] ids = new Integer[n];
        int[] order = new int[n];
        long[] changes = new long[(n + 63) >>> 6];
        // Store the population in a different order. Each admissible singleton
        // disagrees with the all-zero parent on one coordinate.
        for (int j = 0; j < n; j++) {
            ids[j] = j;
            gap[j] = Math.abs(lp.cost[j]) * lp.objectiveScale;
            int id = order[j] = n - 1 - j;
            boolean fit = true;
            for (int r = 0; r < m; r++) fit &= use[r][id] <= stock[r];
            if (fit) changes[j >>> 6] |= 1L << j;
        }
        Arrays.sort(ids, Comparator.comparingDouble(j -> gap[j]));
        return new Problem(use, stock, profit, lp.point, price, gap,
                Arrays.stream(ids).mapToInt(Integer::intValue).toArray(), changes, order);
    }

    private enum Mode { NORMAL, MIGRATE, PRESSURE, CANCEL, UNANIMOUS, UNFUNDED }

    private static Receipt run(Problem p, long wanted, Mode mode) throws Exception {
        var b = new PlanningBudget(0, LIMIT, MEMORY, () -> false, System::nanoTime);
        long spent = -1;
        var worker = mode == Mode.MIGRATE ? Executors.newSingleThreadExecutor() : null;
        boolean reopened = false;
        int steps = 0;
        String result = "";
        var diagram = CountPackingDiagram.create(p.use, p.stock, p.profit, wanted,
                p.point, p.price, p.gap, p.rank, b);
        try (diagram) {
            if (diagram != null) {
                while (!diagram.advance()) {}
                if (diagram.rejected()) {
                    long held = mode == Mode.PRESSURE ? MEMORY - b.reservedBytes() - 1 : 0;
                    if (held > 0) check(b.tryReserve(held), "pressure setup");
                    try {
                        long[] changes = mode == Mode.UNANIMOUS ? new long[p.different.length] : p.different;
                        if (mode == Mode.UNFUNDED) {
                            spent = b.searchWork();
                            CountPackingChecks.exhaust(b, () -> diagram.reopen(changes, p.order));
                            check(diagram.result() == null, "unpaid transfer");
                        } else reopened = diagram.reopen(changes, p.order);
                        if (mode == Mode.UNANIMOUS || mode == Mode.PRESSURE)
                            check(!reopened, "invalid transfer");
                    } finally {
                        if (held > 0) b.release(held);
                    }
                }
                if (reopened) {
                    if (mode == Mode.CANCEL) b.cancel();
                    while (true) {
                        long before = b.searchWork();
                        boolean done;
                        try {
                            done = worker != null && (steps & 1) == 0 ?
                                    worker.submit(diagram::advance).get() : diagram.advance();
                            check(mode != Mode.CANCEL, "ignored cancellation");
                        } catch (CancellationException expected) {
                            check(mode == Mode.CANCEL, "unexpected cancellation");
                            break;
                        }
                        long charged = b.searchWork() - before;
                        check(charged >= 0 && b.searchWork() <= LIMIT, "overdraft");
                        steps++;
                        if (done) break;
                        check(charged > 0 && steps < 100_000, "empty continuation");
                    }
                }
                var bits = diagram.result();
                if (bits != null) {
                    check(p.produce(bits) >= wanted, "infeasible result");
                    check(diagram.advance() && bits == diagram.result(), "lost at handoff");
                    result = Arrays.toString(bits);
                }
            }
        } finally {
            if (worker != null) worker.shutdownNow();
        }
        if (diagram != null) check(!diagram.reopen(p.different, p.order), "reopened released state");
        long used = spent < 0 ? b.searchWork() : spent;
        check(b.reservedBytes() == 0 && used <= LIMIT, "accounting");
        return new Receipt(reopened, steps, result, used, b.peakBytes());
    }

    public static void main(String[] args) throws Exception {
        int trials = 0, recovered = 0;
        boolean exercised = false;
        for (int t = 0; t < 96; t++) {
            var p = build(8 + t % 7, 1 + t % 6, 0x241116AFL + t, t % 7 == 0 ? 1L << 34 : 1);
            long best = p.best();
            var r = run(p, best, Mode.NORMAL);
            check(run(p, best + 1, Mode.NORMAL).bits.isEmpty(), "impossible integer result");
            if (r.opened) {
                trials++;
                if (!r.bits.isEmpty()) recovered++;
                check(r.equals(run(p, best, Mode.MIGRATE)), "small replay changed");
            }
        }
        for (int t = 0; t < 10; t++) {
            var p = build(80 + 13 * t, 6 + t, 0x36ad08L + t, 1);
            long goal = p.ceiling() - p.stock.length;
            var r = run(p, goal, Mode.NORMAL);
            if (r.opened && r.steps > 1) {
                check(r.equals(run(p, goal, Mode.MIGRATE)), "handoff changed");
                run(p, goal, Mode.UNANIMOUS);
                run(p, goal, Mode.PRESSURE);
                run(p, goal, Mode.UNFUNDED);
                check(run(p, goal, Mode.CANCEL).opened, "cancellation not reached");
                exercised = true;
            }
        }
        System.out.println("opened=" + trials + " recovered=" + recovered + " resumed=" + exercised);
        check(exercised && trials > 0 && recovered > 0, "transfer untested");
    }
}
