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

    // The right table is streamed. A pruned prefix must not lose a
    // sibling; changed must be sufficient to reconstruct the exact mask.
    private static void prefixes() {
        var budget = new PlanningBudget(0, 2_000_000, MEMORY, () -> false, System::nanoTime);
        long[] prefix = new long[13];
        for (int free = 1; free <= 10; free++) {
            long freeMask = (1L << free) - 1;
            for (int radius : new int[] {0, 12, 19, 48}) {
                var sets = new CountPackingExchange.Subsets(0, 12, radius, freeMask << 52, budget, true);
                sets.next();
                sets.reset(52, 64);
                boolean[] found = new boolean[4096];
                int forbidden = (1 << (free / 2)) | (1 << 9);
                for (long word; (word = sets.next()) != -1L;) {
                    for (int k = sets.changed; k < sets.count; k++)
                        prefix[k + 1] = prefix[k] | (1L << sets.chosen[k]);
                    check(prefix[sets.count] == word && Long.bitCount(word) == sets.count, "stale prefix");
                    int mask = (int) (word >>> 52);
                    if ((mask & forbidden) == forbidden) {
                        sets.skipChildren();
                    } else {
                        check(!found[mask], mask);
                        found[mask] = true;
                    }
                }
                for (int mask = 0; mask < found.length; mask++) {
                    int total = 0;
                    for (int i = free; i < 12; i++) if ((mask & (1 << i)) != 0) total += i + 1;
                    check(found[mask] == (total <= radius && (mask & forbidden) != forbidden), mask);
                }
            }
        }
    }

    private static long choices(int next, int left) {
        long total = 1;
        for (int rank = next; rank <= 32 && rank <= left; rank++)
            total += choices(rank + 1, left - rank);
        return total;
    }

    private static void windows() {
        var budget = new PlanningBudget(0, 30_000_000, MEMORY, () -> false, System::nanoTime);
        for (int f = 7; f <= 30; f += 3) {
            var w = CountPackingSchedule.ranked(65, f, budget, CountPackingSchedule.Radius.SINGLE);
            if (w == null) continue;
            check(w.free() == (f + 1) / 2, "wrong free prefix");
            for (var radius : CountPackingSchedule.Radius.values()) {
                var wider = CountPackingSchedule.ranked(65, f, budget, radius);
                // Enumerate only paid positions and account exactly for
                // each assignment of the independent free prefix.
                long expected = choices(wider.free() + 1, wider.radius()) << wider.free();
                check(expected == wider.points(), "incorrect ranked footprint");
            }
            for (var plan : new CountPackingSchedule.Ranked[] {w, w.interlace()}) {
                long seen = 0;
                for (int rank = 0; rank < 32; rank++) {
                    int left = plan.left(rank);
                    check(left >= 0 && left < 64 && left / 2 == rank, "price pair was displaced");
                    check(rank >= plan.free() || (left & 1) == 1, "free prefix was moved");
                    seen |= (1L << left) | (1L << (left ^ 1));
                }
                check(seen == -1L, "missing price column");
            }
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
        var w = CountPackingSchedule.ranked(100, 9, budget, CountPackingSchedule.Radius.SINGLE);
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

    // Choose the same side of two expensive price pairs. Their
    // joint rank exceeds the radius, but each change fits separately.
    private static void disjoint() {
        var budget = new PlanningBudget(0, 20_000_000, MEMORY, () -> false, System::nanoTime);
        var w = CountPackingSchedule.ranked(64, 9, budget, CountPackingSchedule.Radius.SINGLE);
        check(w != null && w.radius() >= 32 && w.radius() < 62, "fixture radius");
        long prefix = (1L << w.free()) - 1;
        long flexible = prefix | prefix << 32;
        long target = 1L << 59 | 1L << 63;
        var straight = new CountPackingSchedule.Ranked(w.radius(), w.points(), w.free(), false, false);
        for (var plan : new CountPackingSchedule.Ranked[] {straight, w, w.interlace()}) {
            long[][] a = new long[8][64];
            long[] b = new long[8], prices = new long[8];
            Arrays.fill(prices, 1);
            for (int i = 0; i < 64; i++) {
                int j = plan.left(i % 32) ^ (i / 32);
                int row = 2 * (j / 16);
                a[row][i] = 1L << (j % 16);
                a[row + 1][i] = -a[row][i];
                b[row] = target >>> (j / 16 * 16) & 65535L;
                b[row + 1] = -b[row];
            }
            try (var index = new CountPackingNeighborhood(a, b, 0, budget, flexible, prices, 3, plan)) {
                while (!index.step()) {}
                check(!index.provedInfeasible(), "projection made a global claim");
                check(index.feasible() == (plan != straight), "complementary pair");
                if (index.feasible()) {
                    long restored = 0;
                    for (int i = 0; i < 64; i++) if ((index.assignment() & (1L << i)) != 0)
                        restored |= 1L << (plan.left(i % 32) ^ (i / 32));
                    check(restored == target, "wrong lifted assignment");
                }
            }
        }
        check(budget.reservedBytes() == 0, "paired workspace leak");
    }

    private static void interrupted() {
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1, MEMORY, cancel::get, System::nanoTime);
        try {
            CountPackingSchedule.ranked(80, 12, budget);
            throw new AssertionError("work not metered");
        } catch (PlanningBudget.Exhausted expected) {
            check(budget.reservedBytes() == 0, "interrupted reservation");
        }
        cancel.set(true);
        var cancelled = new PlanningBudget(0, 10_000, MEMORY, cancel::get, System::nanoTime);
        try {
            CountPackingSchedule.ranked(80, 12, cancelled);
            throw new AssertionError("cancellation ignored");
        } catch (CancellationException expected) {
            check(cancelled.reservedBytes() == 0, "cancelled reservation");
        }
    }

    public static void main(String[] args) {
        masks();
        prefixes();
        windows();
        exact();
        disjoint();
        interrupted();
    }
}
