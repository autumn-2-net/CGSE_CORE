// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** A positive-price exterior column can be necessary even under unanimous parents. */
public final class CountPackingPricedEndpointTest {
    private static final long CAP = 4_200_000L, MEMORY = 16L << 20;
    private enum Mode { LOCAL, MIGRATE, PRESSURE, CANCEL, SHORT }
    private record Ledger(long work, long peak, int calls, boolean hit) {}

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private record Order(long[][] a, long[] stock, long[] value, long target,
                         double[] point, double[] price, double[] loss, int[] rank) {
        void replay(boolean[] choices) {
            long[] left = stock.clone();
            long made = 0;
            for (int i = 0; i < choices.length; i++) if (choices[i]) {
                made = Math.addExact(made, value[i]);
                for (int r = 0; r < left.length; r++) {
                    left[r] = Math.subtractExact(left[r], a[r][i]);
                    check(left[r] >= 0, "insufficient stock");
                }
            }
            check(made >= target && choices[value.length - 1], "delivery");
        }
    }

    private static void shuffle(SplittableRandom random, int[] ids) {
        for (int i = ids.length - 1; i > 0; i--) {
            int j = random.nextInt(i + 1), t = ids[i];
            ids[i] = ids[j];
            ids[j] = t;
        }
    }

    // Ordinary columns occur in two shuffled groups with the same row sums.
    // Half of each ordinary column attains the LP upper bound, sum(stock).
    // Every ordinary load is even, every stock is odd (in units of scale).
    // Without the last column at least m units go unused. Its price penalty
    // is m-1, so using it requires exact consumption in every row.
    private static Order build(long seed, int k, int m, long scale, boolean positive) {
        var random = new SplittableRandom(seed);
        int n = k * 2;
        long[][] a = new long[m][n + 1];
        long[] stock = new long[m], value = new long[n + 1];
        double[] point = new double[n + 1], price = new double[m], loss = new double[n + 1];
        int[] permutation = new int[n], mates = new int[k - 1], rank = new int[n + 1];
        Arrays.fill(point, 0, n, .5);
        Arrays.fill(price, 1.);
        Arrays.setAll(permutation, j -> j);
        Arrays.setAll(mates, j -> j);
        Arrays.setAll(rank, j -> j);
        shuffle(random, permutation);
        long total = 0;
        for (int r = 0; r < m; r++) {
            shuffle(random, mates);
            for (int j = 0; j < k - 1; j++) {
                long w = 2 * random.nextLong(2, 14) * scale;
                a[r][permutation[j]] = a[r][permutation[k + mates[j]]] = w;
                stock[r] += w;
            }
            long repair = (2 * random.nextInt(2, 14) + 1L) * scale;
            a[r][permutation[k - 1]] = repair - scale;
            a[r][permutation[n - 1]] = repair + scale;
            stock[r] += repair;
            // An even first coefficient makes the negative companion impossible.
            a[r][n] = repair + (!positive && r == 0 ? scale : 0);
            total += stock[r];
            for (int j = 0; j <= n; j++) value[j] += a[r][j];
        }
        long penalty = (m - 1) * scale;
        value[n] -= penalty;
        loss[n] = penalty;
        var order = new Order(a, stock, value, total - penalty, point, price, loss, rank);
        if (positive) {
            boolean[] hidden = new boolean[n + 1];
            for (int i = 0; i < k - 1; i++) hidden[permutation[i]] = true;
            hidden[n] = true;
            order.replay(hidden);
        }
        return order;
    }

    private static Ledger run(Order x, Mode mode, ExecutorService worker, boolean positive) throws Exception {
        var b = new PlanningBudget(0, CAP, MEMORY, () -> false, System::nanoTime);
        long[] unanimous = new long[(x.value.length + 63) >>> 6];
        int calls = 0, active = 0;
        long held = 0, spent = -1;
        boolean hit = false;
        try (var q = CountPackingDiagram.create(x.a, x.stock, x.value, x.target, x.point, x.price,
                x.loss, x.rank, b)) {
            check(q != null, "startup");
            boolean opened = false;
            for (;;) {
                long before = b.searchWork();
                boolean interrupt = opened && ++active == 3;
                if (interrupt && mode == Mode.CANCEL) b.cancel();
                if (interrupt && mode == Mode.SHORT) {
                    spent = before;
                    CountPackingChecks.exhaust(b, q::advance);
                    check(q.result() == null, "unpaid transfer");
                    break;
                }
                boolean done;
                try {
                    done = mode == Mode.MIGRATE && (calls & 1) == 0 ?
                            worker.submit(q::advance).get() : q.advance();
                    check(!interrupt || mode != Mode.CANCEL, "ignored cancellation");
                } catch (CancellationException expected) {
                    check(interrupt && mode == Mode.CANCEL, "unexpected cancellation");
                    break;
                }
                long paid = b.searchWork() - before;
                check(paid >= 0 && b.searchWork() <= CAP, "overdraw");
                calls++;
                if (!done) {
                    check(paid > 0, "stalled");
                    continue;
                }
                if (opened) break;
                check(q.result() == null, "required exterior was omitted");
                opened = q.reopen(unanimous, x.rank);
                check(opened, "unanimity hid priced exterior");
                if (mode == Mode.PRESSURE) {
                    held = MEMORY - b.reservedBytes() - 1;
                    check(b.tryReserve(held), "workspace");
                }
            }
            if (mode == Mode.CANCEL || mode == Mode.SHORT) check(active >= 3, "unreached interruption");
            boolean[] y = q.result();
            if (y != null) {
                check(positive, "false witness");
                x.replay(y);
                check(q.advance() && y == q.result(), "lost result");
                hit = true;
            }
        } finally {
            if (held != 0) b.release(held);
        }
        long used = spent < 0 ? b.searchWork() : spent;
        check(b.reservedBytes() == 0 && used <= CAP, "account leak");
        return new Ledger(used, b.peakBytes(), calls, hit);
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            int hits = 0;
            for (int i = 0; i < 16; i++) {
                long key = 0x51b773aL + i * 0x3737beefL;
                int k = 14 + i, m = 3 + i % 4;
                long scale = i % 3 == 0 ? 1L << 28 : 1L;
                var model = build(key, k, m, scale, true);
                var result = run(model, Mode.LOCAL, worker, true);
                check(result.equals(run(model, Mode.MIGRATE, worker, true)), "migration drift");
                if (result.hit) hits++;
                var negative = build(key, k, m, scale, false);
                var full = run(negative, Mode.LOCAL, worker, false);
                if (i % 4 == 0) {
                    check(full.equals(run(negative, Mode.MIGRATE, worker, false)), "cost drift");
                    run(negative, Mode.CANCEL, worker, false);
                    check(run(negative, Mode.PRESSURE, worker, false).work < full.work, "memory refusal");
                    check(run(negative, Mode.SHORT, worker, false).work < full.work, "request stop");
                }
            }
            check(hits > 0, "no unanimous priced transfer");
            System.out.println("Priced endpoints replayed " + hits + "/16, all 16 impossible companions rejected");
        } finally {
            worker.shutdownNow();
        }
    }
}
