// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.function.LongConsumer;

/**
 * An immutable exchange basis after preparation. One pass over an input
 * population serves every local search and both sides of the pair index.
 * Votes are in model order. Bits, ranks and vectors are in packing order.
 */
final class CountPackingLayout implements AutoCloseable {
    final PlanningBudget budget;
    final CountPackingPopulation.Member[] parents;
    final int n, d, size, radius;
    final long[][] load;
    final long[] value;
    final long target;
    final int[] incidence;
    final Integer[] rank;
    final double[] penalty, scale, rate;
    final double[][] vectors;
    final double gap;
    final long seed;
    double total;

    private final CountPackingVolume.Prior prior;
    private final int[] columns;
    private final double[] freedom;
    private long memory;
    private int row, column, scans, arithmetic;
    private boolean ready;

    static CountPackingLayout create(CountPackingPopulation.Member[] parents, long[][] load, long[] value,
            long target, int[] columns, int[] byLoss, CountPackingVolume.Prior prior, PlanningBudget budget) {
        return create(parents, load, value, target, columns, byLoss, prior, budget, null);
    }

    static CountPackingLayout create(CountPackingPopulation.Member[] parents, long[][] load, long[] value,
            long target, int[] columns, int[] byLoss, CountPackingVolume.Prior prior, PlanningBudget budget,
            LongConsumer denied) {
        if (prior == null || parents.length == 0 || parents[0].amount != null) return null;
        int n = value.length, d = prior.price.length + 1;
        long bytes = 512L + 88L * n + 8L * n * d + 16L * d;
        if (!budget.tryReserveSpare(bytes)) {
            if (denied != null) denied.accept(bytes);
            return null;
        }
        try {
            var basis = new CountPackingLayout(parents, load, value, target, columns, byLoss, prior, budget, bytes);
            if (!(basis.gap > 0.) || !Double.isFinite(basis.gap)) return null;
            bytes = 0;
            return basis;
        } finally {
            budget.release(bytes);
        }
    }

    private CountPackingLayout(CountPackingPopulation.Member[] parents, long[][] load, long[] value,
            long target, int[] columns, int[] byLoss, CountPackingVolume.Prior prior, PlanningBudget budget,
            long bytes) {
        this.budget = budget;
        this.parents = parents;
        this.size = parents.length;
        this.load = load;
        this.value = value;
        this.target = target;
        this.columns = columns;
        this.prior = prior;
        memory = bytes;
        d = prior.price.length + 1;
        n = value.length;
        seed = 0x9e3779b97f4a7c15L ^ ((long) n << 32) ^ d;
        rank = new Integer[n];
        incidence = new int[n];
        freedom = new double[n];
        penalty = new double[n];
        scale = new double[d];
        rate = new double[d];
        vectors = new double[n][d];
        double margin = -target;
        for (int j = 0; j < n; j++) margin += prior.point[columns[j]] * value[j];
        gap = margin;
        double sum = 0.;
        int count = 0;
        for (int j : byLoss) {
            sum += prior.cost[columns[j]];
            if (sum > gap) break;
            ++count;
        }
        // The cumulative price is used for proposal density only. Every
        // disagreement and even unanimous exterior columns can still move.
        radius = Math.min(n, Math.max(2, (count + d + 1) / 2));
        budget.wordOperations(4 * n, 2 * n);
    }

    long bytes() { return memory; }

    boolean ready() { return ready; }

    boolean advance() {
        if (ready) return true;
        if (memory == 0) throw new IllegalStateException("Released exchange basis");
        arithmetic = scans = 0;
        if (row < d) row(row++);
        else if (column < n) column(column++);
        else prepare();
        budget.wordOperations(arithmetic, scans);
        return ready;
    }

    private void row(int r) {
        double sum = 0, ss = 0;
        for (int j = 0; j < n; j++) {
            double x = r == d - 1 ? -value[j] : load[j][r];
            sum += x;
            ss += x * x;
        }
        double dev = Math.max(1., Math.sqrt(Math.max(0., ss / n - (sum / n) * (sum / n))));
        scale[r] = 1. / dev;
        total += rate[r] = dev * (r == d - 1 ? 1. : prior.price[r]);
        for (int j = 0; j < n; j++) vectors[j][r] = (r == d - 1 ? -value[j] : load[j][r]) * scale[r];
        arithmetic += 4 * n + 11;
        scans += 2 * n;
    }

    private void column(int j) {
        rank[j] = j;
        int used = 0;
        for (int i = 0; i < size; i++)
            if ((parents[i].bits[j >>> 6] & (1L << j)) != 0) ++used;
        incidence[columns[j]] = used;
        double agreement = 2. * used / size - 1.;
        double x = prior.point[columns[j]], cost = prior.cost[columns[j]];
        penalty[j] = (x > .5 ? cost : -cost) * d / gap;
        double confidence = agreement * agreement * (2 * x - 1.);
        freedom[j] = confidence * confidence * Math.min(1., cost * n / (gap * d));
        arithmetic += size * 2 + 22;
        scans += size + 1;
    }

    private void prepare() {
        Arrays.sort(rank, (a, b) -> {
            scans++;
            return Double.compare(freedom[a], freedom[b]);
        });
        for (int r = 0; r < d; r++) {
            rate[r] = (1. + 2. * d * rate[r] / total) / 3.;
        }
        arithmetic += 6 * d;
        ready = true;
    }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
