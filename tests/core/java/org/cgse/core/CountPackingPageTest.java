// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.Executors;

/** Index preparation has to return to the owning slice as well as queries.
 * Preserve every point, including long runs tied on the partition axis. */
public final class CountPackingPageTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 60_000_000, 128L << 20, () -> false, System::nanoTime);
    }

    private static void exchange() {
        var b = budget();
        var coefficients = new long[35][64];
        var bounds = new long[35];
        for (int j = 0; j < 64; j++) coefficients[34][j] = -1;
        bounds[34] = -8;
        long step = 0;
        try (var e = new CountPackingExchange(coefficients, bounds, 0, b, 4)) {
            for (;;) {
                long before = b.searchWork();
                boolean done = e.step();
                step = Math.max(step, b.searchWork() - before);
                if (done) break;
            }
            if (!e.feasible() || Long.bitCount(e.assignment()) != 8) throw new AssertionError("Lost eight-flip witness");
        }
        if (b.reservedBytes() != 0 || step > 4096) throw new AssertionError("Unbounded exchange step " + step);
    }

    public static void main(String[] args) throws Exception {
        exchange();
        var random = new Random(360875);
        var worker = Executors.newSingleThreadExecutor();
        var partition = new CountPackingPartition();
        try {
            for (int pass = 0; pass < 48; pass++) {
                int from = 1 + pass, n = 1023 + random.nextInt(7000), end = from + n;
                int[] order = new int[end + 1];
                long[] keys = new long[order.length];
                boolean compact = pass % 2 == 0;
                var vectors = new CountPackingValues(order.length, compact ? CountPackingValues.Width.INT : CountPackingValues.Width.LONG);
                for (int i = from; i < end; i++) {
                    int value = switch (pass % 5) {
                        case 0 -> i;
                        case 1 -> -i;
                        case 2 -> 0;
                        case 3 -> random.nextInt(3);
                        default -> random.nextInt();
                    };
                    order[i] = i;
                    keys[i] = value * (compact ? 1 : 1L << 28);
                    vectors.set(i, keys[i]);
                }
                if (pass % 3 == 0) {
                    int mid = (from + end - 1) / 2;
                    order[mid] = from;
                    order[from] = mid;
                }
                var b = budget();
                long[] spread = { 1 }, low = { 0 }, high = { 0 };
                int steps = 0;
                for (;;) {
                    long before = b.searchWork();
                    boolean done = ++steps % 2 == 0
                            ? worker.submit(() -> partition.step(vectors, order, from, end, spread, low, high, compact, b)).get()
                            : partition.step(vectors, order, from, end, spread, low, high, compact, b);
                    if (b.searchWork() - before > 512) throw new AssertionError("Partition swallowed a slice");
                    if (done) break;
                }
                if (steps < 2 || order[from - 1] != 0 || order[end] != 0) throw new AssertionError("Page boundaries");
                Integer[] expected = new Integer[n];
                Arrays.setAll(expected, j -> from + j);
                Arrays.sort(expected, (i, j) -> keys[i] == keys[j] ? Integer.compare(i, j) : Long.compare(keys[i], keys[j]));
                int middle = from + n / 2;
                // Median partition promises disjoint halves, not sorted children.
                int[] rank = new int[order.length];
                for (int j = 0; j < n; j++) rank[expected[j]] = from + j;
                for (int j = from; j < end; j++) {
                    int r = rank[order[j]];
                    if (r == 0 || (j < middle) != (r < middle)) throw new AssertionError("Partition " + pass + " point " + j);
                    rank[order[j]] = 0;
                }
            }
        } finally {
            worker.shutdownNow();
        }
    }
}
