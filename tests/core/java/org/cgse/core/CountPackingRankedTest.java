// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A mask is a change to a seed. Only the resulting physical quantities have force. */
public final class CountPackingRankedTest {
    private static final long MEMORY = 32L << 20;
    private static void check(boolean ok, Object context) {
        if (!ok) throw new AssertionError(context);
    }

    private static void masks() {
        var budget = new PlanningBudget(0, 20_000_000, MEMORY, () -> false, System::nanoTime);
        for (int bits = 2; bits <= 11; bits++) {
            for (int fixed = 0; fixed <= 1; fixed++) {
                int offset = fixed * (64 - bits);
                int free = (fixed == 0 ? 1 : 3) | (1 << (bits / 2));
                for (int cost = 0; cost <= 2 * bits; cost++) {
                    boolean[] actual = new boolean[1 << bits];
                    var sets = new CountPackingExchange.Subsets(offset, offset + bits, cost,
                            (long) free << offset, budget, true);
                    for (long word; (word = sets.next()) != -1L;) {
                        int mask = (int) (word >>> offset);
                        check(!actual[mask] && word == ((long) mask << offset), mask);
                        actual[mask] = true;
                    }
                    for (int mask = 0; mask < actual.length; mask++) {
                        int sum = 0;
                        for (int j = 0; j < bits; j++) if ((mask & ~free & (1 << j)) != 0) sum += j + 1;
                        check(actual[mask] == (sum <= cost), mask);
                    }
                }
            }
        }
        check(budget.reservedBytes() == 0, "iterator retained bytes");
    }

    private static void windows() {
        var budget = new PlanningBudget(0, 30_000_000, MEMORY, () -> false, System::nanoTime);
        for (int f = 7; f <= 30; f += 3) {
            var w = CountPackingSchedule.ranked(65, f, 11, 3_145_728, budget);
            if (w == null) continue;
            check(w.free() == (f + 1) / 2, "wrong free prefix");
            long prefix = (1L << w.free()) - 1;
            var sets = new CountPackingExchange.Subsets(0, 32, w.radius(), prefix | (prefix << 32), budget, true);
            for (int h = 0; h <= 32; h += 32) {
                sets.reset(h, h + 32);
                int actual = 0;
                while (sets.next() != -1L) actual++;
                check(actual == w.points(), "allocation disagrees with traversal");
            }
        }
        check(budget.reservedBytes() == 0, "polynomial scratch retained");
    }

    private static void exact() {
        var budget = new PlanningBudget(0, 8_000_000, MEMORY, () -> false, System::nanoTime);
        var w = CountPackingSchedule.ranked(100, 9, 7, 3_145_728, budget);
        check(w != null && w.free() == 5, "not admitted");
        long prefix = (1L << w.free()) - 1;
        long flex = prefix | (prefix << 32);
        // Each pair of inequalities fixes a block exactly. The solution
        // needs more than four changes on both sides and uses the sign bit.
        long seed = 0x88ff88ff88ff88ffL;
        long wanted = seed ^ flex ^ (1L << 5) ^ (1L << 63);
        var a = new long[8][64];
        var b = new long[8];
        var prices = new long[8];
        Arrays.fill(prices, 1);
        for (int i = 0; i < 4; i++) {
            for (int c = 0; c < 16; c++) {
                a[2 * i][16 * i + c] = 1L << c;
                a[2 * i + 1][16 * i + c] = -(1L << c);
            }
            b[2 * i] = (wanted >>> (16 * i)) & 65535;
            b[2 * i + 1] = -b[2 * i];
        }
        try (var index = new CountPackingNeighborhood(a, b, seed, budget, flex, prices, 3, w)) {
            while (!index.step()) {}
            check(index.feasible() && index.assignment() == wanted, "changed a constrained bit");
        }
        for (int mode = 0; mode < 2; mode++) {
            var tiny = new PlanningBudget(0, 2_000_000, mode == 0 ? 1024 : MEMORY, () -> false, System::nanoTime);
            long different = mode == 0 ? flex : flex ^ 1 ^ (1L << 9);
            try (var index = new CountPackingNeighborhood(a, b, seed, tiny, different, prices, 3, w)) {
                check(index.step() && !index.feasible() && !index.provedInfeasible(), "decline changed coverage");
            }
            check(tiny.reservedBytes() == 0, "decline retained memory");
        }
        check(budget.reservedBytes() == 0, "closed table retained memory");
    }

    private static void interrupted() {
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1, MEMORY, cancel::get, System::nanoTime);
        try {
            CountPackingSchedule.ranked(80, 12, 15, 2_000_000, budget);
            throw new AssertionError("work not metered");
        } catch (PlanningBudget.Exhausted expected) {
            check(budget.reservedBytes() == 0, "interrupted reservation");
        }
        cancel.set(true);
        var cancelled = new PlanningBudget(0, 10_000, MEMORY, cancel::get, System::nanoTime);
        try {
            CountPackingSchedule.ranked(80, 12, 15, 2_000_000, cancelled);
            throw new AssertionError("cancellation ignored");
        } catch (CancellationException expected) {
            check(cancelled.reservedBytes() == 0, "cancelled reservation");
        }
    }

    public static void main(String[] args) {
        masks();
        windows();
        exact();
        interrupted();
    }
}
