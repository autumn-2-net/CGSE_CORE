// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

public final class CountSubsetSumsTest {
    public static void main(String[] args) {
        var r = new Random(19777);
        for (int sample = 0; sample < 192; sample++) {
            int n = 1 + r.nextInt(10);
            int[] weights = r.ints(n, 1, 32768).toArray();
            if ((sample & 1) == 0) weights[sample % n] = 1 << (sample % 14);
            int cap = 1 + r.nextInt(Arrays.stream(weights).sum());
            check(weights, Math.max(0, cap - r.nextInt(90)), cap);
        }
        check(new int[]{ 4095, 1, 4096, 8191 }, 8192, 8193);
        check(new int[]{ 1, 63, 64, 65 }, 129, 129);
        check(new int[]{ 65, 8192, 987654321, 4194304 }, 987662513, Integer.MAX_VALUE);
        check(new int[]{ 4095, 4096, Integer.MAX_VALUE - 8191 }, Integer.MAX_VALUE, Integer.MAX_VALUE);
        check(new int[]{ Integer.MAX_VALUE - 1 }, Integer.MAX_VALUE, Integer.MAX_VALUE);

        // More choices than the index of a bit inside a word.
        var budget = new PlanningBudget(0, 50_000, 1L << 20, () -> false, System::nanoTime);
        try (var sums = new CountSubsetSums(257, 257, 257, budget)) {
            for (int i = 0; i < 257; i++) do {
                budget.charge(1);
                sums.step(i, 1);
            } while (!sums.shifted());
            if (sums.selected() != 257 || sums.predecessor(257) != 256) throw new AssertionError("index truncation");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked index planes");
    }

    private static void check(int[] weights, int floor, int cap) {
        boolean feasible = false;
        for (int mask = 0; mask < 1 << weights.length; mask++) {
            long sum = 0;
            for (int i = 0; i < weights.length; i++) if ((mask & (1 << i)) != 0) sum += weights[i];
            if (sum >= floor && sum <= cap) { feasible = true; break; }
        }
        var budget = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        try (var sums = new CountSubsetSums(weights.length, floor, cap, budget)) {
            for (int i = 0; i < weights.length && sums.selected() < 0; i++) {
                if (weights[i] > cap) continue;
                do {
                    budget.charge(1);
                    sums.step(i, weights[i]);
                    if (sums.refused()) throw new AssertionError("unused pages were reserved");
                } while (!sums.shifted() && sums.selected() < 0);
            }
            int value = sums.selected();
            if (feasible != (value >= 0) || feasible && (value < floor || value > cap))
                throw new AssertionError("mismatched reachable interval");
            for (int before = weights.length; value > 0;) {
                int id = sums.predecessor(value);
                if (id >= before || value < weights[id]) throw new AssertionError("wrong item origin or reuse");
                before = id;
                value -= weights[id];
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked pages");
    }
}
