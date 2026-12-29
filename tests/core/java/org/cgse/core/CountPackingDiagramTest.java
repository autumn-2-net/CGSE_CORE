// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Comparator;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** A restricted diagram proposes whole choices only. Every row is independently replayed. */
public final class CountPackingDiagramTest {
    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }

    private record Prices(double[] point, double[] price, double[] loss, int[] order) {}
    private record Counts(long work, long peak, int calls, String result) {}
    private record Box(long[][] matrix, long[] capacity, long[] output) {
        static Box random(int n, int m, long seed, long scale) {
            var rng = new Random(seed);
            var matrix = new long[m][n];
            var cap = new long[m];
            var output = new long[n];
            for (int j = 0; j < n; j++) {
                output[j] = scale * (40 + rng.nextInt(80));
                for (int r = 0; r < m; r++) {
                    long v = matrix[r][j] = scale * rng.nextInt(80);
                    output[j] += v / m;
                    cap[r] += v;
                }
            }
            for (int r = 0; r < m; r++) cap[r] /= 2;
            return new Box(matrix, cap, output);
        }

        // The oracle uses raw quantities. No normalized slack or rank is trusted.
        long gain(boolean[] x) {
            long made = 0;
            var stock = capacity.clone();
            for (int j = 0; j < x.length; j++) {
                if (!x[j]) continue;
                for (int r = 0; r < stock.length; r++) {
                    stock[r] = Math.subtractExact(stock[r], matrix[r][j]);
                    if (stock[r] < 0) return -1;
                }
                made = Math.addExact(made, output[j]);
            }
            return made;
        }

        long best() {
            long best = 0;
            var bits = new boolean[output.length];
            for (int mask = 1; mask < (1 << bits.length); mask++) {
                for (int j = 0; j < bits.length; j++) bits[j] = (mask & (1 << j)) != 0;
                best = Math.max(best, gain(bits));
            }
            return best;
        }

        Prices price() {
            var b = new PlanningBudget(0, 32_000_000, 32L << 20, () -> false, System::nanoTime);
            var lp = new CountPackingCore.Relaxation(matrix, capacity, output, b);
            while (!lp.done) check(lp.step(), "LP startup");
            var prices = new double[capacity.length];
            for (int r = 0; r < prices.length; r++) prices[r] = Math.max(0., lp.price(r));
            double[] loss = new double[output.length];
            Integer[] ids = new Integer[loss.length];
            for (int j = 0; j < ids.length; j++) {
                loss[j] = Math.abs(lp.cost[j]) * lp.objectiveScale;
                ids[j] = j;
            }
            Arrays.sort(ids, Comparator.comparingDouble(j -> loss[j]));
            return new Prices(Arrays.copyOf(lp.point, loss.length), prices, loss,
                    Arrays.stream(ids).mapToInt(Integer::intValue).toArray());
        }
    }

    private static Counts run(Box box, Prices prices, long goal, long grant, int mode) throws Exception {
        var budget = new PlanningBudget(0, grant, 32L << 20, () -> false, System::nanoTime);
        var worker = mode == 1 ? Executors.newSingleThreadExecutor() : null;
        long held = mode == 3 ? (32L << 20) - 4096 : 0;
        if (held != 0) check(budget.tryReserve(held), "pressure setup");
        String result = "";
        int calls = 0;
        try (var dd = CountPackingDiagram.create(box.matrix, box.capacity, box.output, goal, prices.point, prices.price,
                prices.loss, prices.order, budget)) {
            if (mode == 3) check(dd == null, "unfunded setup");
            if (dd != null) {
                while (true) {
                    long start = budget.searchWork();
                    if (mode == 2 && calls == 5) budget.cancel();
                    boolean done;
                    try {
                        done = worker != null && (calls & 1) == 0 ? worker.submit(() -> dd.advance()).get()
                                                                  : dd.advance();
                        check(mode != 2 || calls != 5, "ignored cancellation");
                    } catch (CancellationException expected) {
                        check(mode == 2 && calls == 5, "unexpected cancellation");
                        break;
                    }
                    long used = budget.searchWork() - start;
                    check(used >= 0 && budget.searchWork() <= grant, "exceeded request limit");
                    calls++;
                    if (done) break;
                    check(used > 0 && calls < 100_000, "no continuation");
                }
                var bits = dd.result();
                if (bits != null) {
                    check(bits.length == box.output.length && box.gain(bits) >= goal, "unfunded delivery");
                    result = Arrays.toString(bits);
                    check(dd.advance() && bits == dd.result(), "lost decision");
                }
            }
        } catch (PlanningBudget.Exhausted exhausted) {
            check(mode == 4 && exhausted.limit() == PlanningBudget.Limit.SEARCH_LIMIT &&
                    budget.remainingWork() == 0 && result.isEmpty(), "invalid interruption");
        } finally {
            if (worker != null) worker.shutdownNow();
            if (held != 0) budget.release(held);
        }
        check(budget.reservedBytes() == 0, "leaked diagram");
        return new Counts(budget.searchWork(), budget.peakBytes(), calls, result);
    }

    public static void main(String[] args) throws Exception {
        int hits = 0;
        for (int t = 0; t < 96; t++) {
            var box = Box.random(4 + t % 9, 1 + t % 7, 0x6ff3205eL + t, t % 5 == 0 ? 1L << 35 : 1);
            long optimum = box.best();
            var prices = box.price();
            if (!run(box, prices, optimum, 2_000_000, 0).result.isEmpty()) hits++;
            check(run(box, prices, optimum + 1, 2_000_000, 0).result.isEmpty(), "accepted infeasible integer target");
        }
        check(hits >= 25, "lost integral proposals");
        var box = Box.random(150, 22, 754_371_239, 1);
        var p = box.price();
        double max = 0;
        for (int j = 0; j < p.point.length; j++) max += box.output[j] * p.point[j];
        long goal = (long) max - 175;
        long cap = 7_000_000;
        var reference = run(box, p, goal, cap, 0);
        check(reference.calls > 12, "missing continuation");
        check(reference.equals(run(box, p, goal, cap, 1)), "cross-thread state changed");
        check(run(box, p, goal, cap, 2).calls == 5, "cancel path");
        run(box, p, goal, cap, 3);
        for (long grant : new long[] {1, 12_345, reference.work / 3, reference.work - 1, reference.work + 1})
            run(box, p, goal, grant, 4);
        System.out.println("CountPackingDiagramTest " + hits + "/96 " + reference.work + " " + reference.peak);
    }
}
