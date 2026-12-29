// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Arrays;
import java.util.Random;

/** Differential tests with holes, backtracking and word-boundary shifts. */
public final class CountMessagePathsTest {
    private static final Random RANDOM = new Random(1822351);
    private static int checks, rows, tuples;

    private static void check(boolean ok) {
        checks++;
        if (!ok) throw new AssertionError("Row " + rows + " after " + checks + " checks");
    }

    private static void enumerate(int k, int sum, int[] a, int[] widths, int[] masks,
                                  int[] tuple, int[][] hits, int minimum, int target) {
        if (k == a.length) {
            tuples++;
            if (minimum <= sum && sum <= target)
                for (int i = 0; i < tuple.length; i++) hits[i][tuple[i]]++;
            return;
        }
        for (int v = 0; v <= widths[k]; v++) if ((masks[k] & (1 << v)) != 0) {
            tuple[k] = v;
            enumerate(k + 1, sum + a[k] * v, a, widths, masks, tuple, hits, minimum, target);
        }
    }

    private static void test(int[] a, int[] widths, int rhs) {
        test(a, widths, rhs, rhs);
    }

    private static void test(int[] a, int[] widths, int minimum, int rhs) {
        int n = a.length;
        int[] ids = new int[n];
        int actual = rhs;
        for (int k = 0; k < n; k++) {
            ids[k] = k;
            actual += Math.min(0, a[k] * widths[k]);
        }
        var paths = new CountMessagePaths(ids, a, widths, minimum, rhs);
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        int words = (rhs >>> 6) + 1;
        var scratch = new long[words];
        var trialLayers = new long[n + 1][words + 1];
        var prefix = new double[n + 1][rhs + 1];
        var backward = new double[n + 1][rhs + 1];
        var probabilities = new double[Integer.SIZE];
        Arrays.fill(probabilities, 1);
        for (int pass = 0; pass < 6; pass++) {
            rows++;
            int[] masks = new int[n];
            int[][] hits = new int[n][Integer.SIZE];
            // Visit the full box again after restrictions, including after
            // empty branches. Poison all cells outside the clearing windows.
            for (int k = 0; k < n; k++) {
                int all = -1 >>> (Integer.SIZE - 1 - widths[k]);
                masks[k] = pass % 3 == 0 ? all : all > 0 ? RANDOM.nextInt(all) + 1 : RANDOM.nextInt() | 1;
            }
            enumerate(0, 0, a, widths, masks, new int[n], hits, actual - rhs + minimum, actual);
            int total = Arrays.stream(hits[0]).sum();
            int[] before = masks.clone();
            int change = paths.filter(masks, scratch, budget);
            check((change < 0) == (total == 0));
            if (pass % 2 == 0) paths.cache(budget);
            else paths.release(budget);
            // A different row with a wider target may own the unused words.
            for (var layer : trialLayers) Arrays.fill(layer, -1L);
            int[] trial = before.clone();
            check(paths.trial(trial, scratch, trialLayers, budget) == change);
            if (total == 0) continue;
            check(Arrays.equals(trial, masks));
            // Narrow one variable for a speculative proposal. The next
            // numerical pass must still see the full cached support.
            trial[0] = Integer.lowestOneBit(trial[0]);
            check(paths.trial(trial, scratch, trialLayers, budget) >= 0);
            check((change > 0) != Arrays.equals(masks, before));
            check(paths.filter(masks, scratch, budget) == 0);
            for (int k = 0; k <= n; k++) {
                Arrays.fill(prefix[k], Double.NaN);
                Arrays.fill(backward[k], Double.NaN);
            }
            prefix[0][0] = 1;
            for (int k = 0; k < n; k++) {
                paths.clear(k + 1, prefix[k + 1], budget);
                for (int v = 0; v <= widths[k]; )
                    v = paths.advance(k, v, probabilities, prefix[k], prefix[k + 1], null, null, budget);
            }
            check(Arrays.stream(prefix[n], minimum, rhs + 1).sum() == total);
            Arrays.fill(backward[n], minimum, rhs + 1, 1);
            for (int k = n - 1; k >= 0; k--) {
                var message = new double[Integer.SIZE];
                paths.clear(k, backward[k], budget);
                for (int v = 0; v <= widths[k]; )
                    v = paths.advance(k, v, probabilities, prefix[k], backward[k], backward[k + 1], message, budget);
                for (int v = 0; v <= widths[k]; v++) {
                    check(((masks[k] >>> v & 1) != 0) == (hits[k][v] > 0));
                    check(message[v] == hits[k][v]);
                }
            }
            check(backward[0][0] == total);
        }
        paths.release(budget);
        check(budget.reservedBytes() == 0);
    }

    private static void cacheLifetime() {
        var paths = new CountMessagePaths(new int[]{0, 1}, new int[]{1, 1}, new int[]{3, 3}, 3, 3);
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 4096, () -> false, System::nanoTime);
        long[] scratch = new long[33];
        check(paths.filter(new int[]{15, 15}, scratch, budget) >= 0);
        budget.reserve(4096);
        paths.cache(budget);
        budget.release(4096);
        check(budget.reservedBytes() == 0);
        paths.cache(budget);
        long retained = budget.reservedBytes();
        check(retained > 0);
        paths.cache(budget);
        check(paths.filter(new int[]{15, 15}, scratch, budget) == 0 && budget.reservedBytes() == retained);
        check(paths.filter(new int[]{3, 15}, scratch, budget) == 1 && budget.reservedBytes() == 0);
        paths.cache(budget);
        check(paths.filter(new int[]{15, 15}, scratch, budget) == 0 && budget.reservedBytes() == 0);
        paths.release(budget);
    }

    public static void main(String[] args) {
        cacheLifetime();
        test(new int[]{1, 1}, new int[]{31, 31}, 31);
        test(new int[]{40_000, -40_000}, new int[]{1, 1}, 40_000);
        test(new int[]{70_000, -70_000}, new int[]{1, 1}, 70_000);
        test(new int[]{1024, -1024}, new int[]{1, 1}, 2048);
        test(new int[]{64, -64}, new int[]{15, 15}, 960);
        test(new int[]{-63, 65, 127, -128}, new int[]{2, 3, 2, 3}, 0);
        int[] magnitudes = {1, 2, 3, 5, 7, 31, 32, 63, 64, 65, 127, 128};
        for (int trial = 0; trial < 400; trial++) {
            int n = 2 + RANDOM.nextInt(4), target = 0;
            int[] a = new int[n], widths = new int[n];
            for (int k = 0; k < n; k++) {
                widths[k] = RANDOM.nextInt(4);
                a[k] = magnitudes[RANDOM.nextInt(magnitudes.length)] * (RANDOM.nextBoolean() ? 1 : -1);
                target += Math.abs(a[k]) * RANDOM.nextInt(widths[k] + 1);
            }
            test(a, widths, target);
        }
        test(new int[]{-64}, new int[]{15}, 63, 128);
        test(new int[]{1024, -1024}, new int[]{1, 1}, 63, 2048);
        test(new int[]{64, 1, -3}, new int[]{2, 3, 3}, 64, 127);
        for (int trial = 0; trial < 400; trial++) {
            int n = 1 + RANDOM.nextInt(5), span = 0;
            int[] a = new int[n], widths = new int[n];
            for (int k = 0; k < n; k++) {
                widths[k] = RANDOM.nextInt(4);
                a[k] = magnitudes[RANDOM.nextInt(magnitudes.length)] * (RANDOM.nextBoolean() ? 1 : -1);
                span += Math.abs(a[k]) * widths[k];
            }
            int high = RANDOM.nextInt(span + 1);
            test(a, widths, trial % 2 == 0 ? 0 : RANDOM.nextInt(high + 1), high);
        }
        System.out.println("Sum paths passed " + checks + " checks, " + rows + " rows, " + tuples + " tuples");
    }
}
