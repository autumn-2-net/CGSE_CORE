// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Collections;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.Executors;

/** Enumerate whole bundles without any of the index, pricing or slack update code. */
public final class CountPackingPairsTest {
    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }

    private record Box(long[][] use, long[] value, long[] stock, long goal, long center) {
        long[] free(long choice) {
            long[] balance = Arrays.copyOf(stock, stock.length + 1);
            balance[stock.length] = -goal;
            for (int j = 0; j < value.length; j++) if ((choice & (1L << j)) != 0) {
                for (int r = 0; r < stock.length; r++) balance[r] -= use[j][r];
                balance[stock.length] += value[j];
            }
            return balance;
        }

        boolean exists() {
            for (int x = 0; x < (1 << value.length); x++) {
                if (Long.bitCount(x & ~center) != 2 || Long.bitCount(center & ~x) != 2) continue;
                boolean valid = true;
                for (long v : free(x)) if (v < 0) valid = false;
                if (valid) return true;
            }
            return false;
        }

        CountPackingPairs join(PlanningBudget b, Random random) {
            Integer[] rank = new Integer[value.length];
            for (int i = 0; i < rank.length; ++i) rank[i] = i;
            Collections.shuffle(Arrays.asList(rank), random);
            double[] scale = new double[stock.length + 1];
            Arrays.fill(scale, 1.);
            return CountPackingPairs.create(b, use, value, goal, rank, scale, rank.length, 1);
        }
    }

    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
    }

    private static boolean independent(Random random, Box box) {
        boolean exact = box.exists();
        var b = budget(1_000_000, 1L << 20);
        try (var join = box.join(b, random)) {
            long[] bits = {box.center}, balance = box.free(box.center);
            join.observe(bits, balance, 1, 1);
            // The producer immediately reuses both buffers.
            bits[0] = -1;
            Arrays.fill(balance, -1L);
            while (!join.step()) {}
            long gain = join.supply(bits, balance);
            check(exact == (gain >= 0), "join differs from exhaustive two-for-two");
            if (exact) {
                check(Long.bitCount(bits[0] & ~box.center) == 2 && Long.bitCount(box.center & ~bits[0]) == 2,
                        "repeated a column");
                long[] witness = box.free(bits[0]);
                for (int r = 0; r < box.stock.length; r++)
                    check(witness[r] == balance[r] && balance[r] >= 0, "bad inventory");
                check(gain == box.goal + witness[box.stock.length] && gain >= box.goal, "bad goal");
            } else {
                check(bits[0] == -1 && balance[0] == -1, "failed trial modified live child");
            }
        }
        check(b.reservedBytes() == 0, "leak");
        return exact;
    }

    private static void randomized() {
        Random rnd = new Random(881216);
        int hits = 0;
        for (int j = 0; j < 300; j++) {
            int n = 4 + rnd.nextInt(7), m = 1 + rnd.nextInt(32);
            long[][] load = new long[n][m];
            long[] gain = new long[n], stock = new long[m];
            long scale = (j & 1) == 0 ? 1 : (1L << 38) + 1;
            for (int i = 0; i < n; i++) {
                for (int r = 0; r < m; r++) load[i][r] = scale * rnd.nextInt(20);
                gain[i] = scale * rnd.nextInt(23);
            }
            for (int r = 0; r < m; r++) stock[r] = scale * (n * 6 + rnd.nextInt(n * 2)) - rnd.nextInt(2);
            var box = new Box(load, gain, stock, scale * rnd.nextInt(n * 11) + 1, (1L << n / 2) - 1);
            if (independent(rnd, box)) hits++;
        }
        check(hits > 0 && hits < 300, "one-sided oracle");
    }

    // The final row defeats every approximate hit. Its slack is positive but
    // the refill consumes two of this ingredient. Many tied masks need resumes.
    private static void dense() throws Exception {
        int n = 32, m = 17;
        long[][] load = new long[n][m];
        long[] gain = new long[n], stock = new long[m];
        Arrays.fill(gain, 1L);
        for (int i = n / 2; i < n; i++) load[i][m - 1] = 1;
        stock[m - 1] = 1;
        Box box = new Box(load, gain, stock, n / 2, (1L << n / 2) - 1);
        long baseline = 0;
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int mode = 0; mode < 5; mode++) {
                var b = budget(3_000_000, mode == 3 ? 4096 : 1L << 20);
                int calls = 0;
                try (var join = box.join(b, new Random(182))) {
                    join.observe(new long[]{box.center}, box.free(box.center), 0., 2);
                    while (true) {
                    if (mode == 4) {
                        CountPackingChecks.exhaust(b, join::step);
                        break;
                    }
                        if (mode == 2 && calls == 20) b.cancel();
                        boolean end = mode == 1 && (calls & 1) == 0 ?
                                worker.submit(() -> join.step()).get() : join.step();
                    check(b.searchWork() <= 3_000_000, "unbounded request");
                        calls++;
                        if (end) break;
                    }
                    check(mode != 2 && join.supply(new long[1], new long[m]) < 0, "accepted a false hit");
                } catch (CancellationException e) {
                    check(mode == 2, "unexpected cancellation");
                }
                check(b.reservedBytes() == 0, "leaked index");
                if (mode == 0) {
                    check(calls > 21, "missing continuation");
                    baseline = b.searchWork();
                } else if (mode == 1) check(b.searchWork() == baseline, "resumed on wrong clock");
                else if (mode != 4) check(b.searchWork() < baseline, "resumed after stop");
            }
        } finally {
            worker.shutdownNow();
        }
    }

    // Keep a query suspended while a producer replaces every buffered hint.
    // Only the original center has the two-for-two completion.
    private static void liveHints() {
        var b = budget(1_000_000, 1L << 20);
        var box = new Box(new long[][]{{1}, {1}, {1}, {1}}, new long[]{1, 1, 3, 3},
                new long[]{2}, 6, 3);
        try (var join = box.join(b, new Random(13))) {
            check(!join.ready(), "Empty consumer");
            join.observe(new long[]{box.center}, box.free(box.center), 5., 0);
            check(join.ready() && !join.step(), "Missing resumable query");
            for (int mask : new int[]{5, 6, 9, 10}) {
                join.observe(new long[]{mask}, box.free(mask), 1. / mask, mask);
            }
            while (!join.step()) {}
            var bits = new long[1];
            check(join.supply(bits, new long[1]) == 6 && bits[0] == 12, "Producer rewrote active exchange");
        }
        try (var join = box.join(b, new Random(17))) {
            join.observe(new long[]{5}, box.free(5), 2., 1);
            while (join.ready()) check(!join.step(), "Invalid center returned a completion");
            join.observe(new long[]{box.center}, box.free(box.center), 1., 2);
            check(join.ready(), "No wake-up after draining hints");
            while (!join.step()) {}
            check(join.supply(new long[1], new long[1]) == 6, "Dropped later improvement");
        }
        check(b.reservedBytes() == 0, "Leaked query or hint");
    }

    public static void main(String[] args) throws Exception {
        liveHints();
        randomized();
        dense();
        System.out.println("CountPackingPairsTest PASS");
    }
}
