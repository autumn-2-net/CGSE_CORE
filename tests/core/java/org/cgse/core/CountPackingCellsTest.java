// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Planted exact intersections, including negative cell indices and the high bit. */
public final class CountPackingCellsTest {
    private static final long MEMORY = 32L << 20;

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static long sum(long[] row, long mask) {
        long x = 0;
        for (int i = 0; i < row.length; i++) if ((mask & (1L << i)) != 0) x += row[i];
        return x;
    }

    private static void exactFace(int columns, long unit, int trial) {
        var random = new Random(58431L + trial);
        int half = columns / 2, capacity = 2 + trial % 6;
        long seed = random.nextLong();
        long flexible = 1L | (1L << (columns - 1));
        long desired = seed ^ flexible ^ (1L << random.nextInt(half)) ^ (1L << (half + random.nextInt(half)));
        var rows = new long[capacity + 1][columns];
        var rhs = new long[rows.length];
        var prices = new long[rows.length];
        Arrays.fill(prices, 1);
        for (int j = 0; j < columns; j++) {
            for (int r = 0; r < capacity; r++) {
                rows[r][j] = unit * (1 + random.nextInt(31));
                rows[capacity][j] -= rows[r][j];
            }
        }
        for (int r = 0; r < rows.length; r++) rhs[r] = sum(rows[r], desired);

        var budget = new PlanningBudget(0, 1_000_000, MEMORY, () -> false, System::nanoTime);
        try (var search = new CountPackingNeighborhood(rows, rhs, seed, budget, flexible, prices, 1)) {
            while (!search.step()) {}
            check(search.feasible(), trial);
            for (int r = 0; r < rows.length; r++)
                check(sum(rows[r], search.assignment()) == rhs[r], "Inexact row " + r);
        }
        check(budget.reservedBytes() == 0, "Reservation leaked");
    }

    private static void declined(long bytes, long price) {
        var budget = new PlanningBudget(0, 1_000_000, bytes, () -> false, System::nanoTime);
        var rows = new long[][] {{1, 3, 2, 5}, {-2, -6, -5, -10}};
        try (var search = new CountPackingNeighborhood(rows, new long[]{2, -5}, 0, budget, 3,
                new long[] {price, 1}, 1)) {
            check(search.step() && !search.feasible() && !search.provedInfeasible(), "Decline exported a proof");
        }
        check(budget.reservedBytes() == 0, "Decline leak");
    }

    private static void cancelled() {
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_000_000, MEMORY, cancel::get, System::nanoTime);
        long[][] rows = new long[2][64];
        Arrays.fill(rows[0], 2);
        Arrays.fill(rows[1], -2);
        try (var match = new CountPackingNeighborhood(rows, new long[]{15, -15}, 0, budget,
                7, new long[] {1, 1}, 2)) {
            for (int i = 0; i < 200; i++) check(!match.step(), i);
            cancel.set(true);
            while (!match.step()) {}
            throw new AssertionError("Unavailable cancellation");
        } catch (CancellationException expected) {
            check(budget.reservedBytes() == 0, "Cancel leak");
        }
    }

    // Every bit may flip on both sides. Exact equalities have a zero
    // weighted gap, so the neighboring-cell approximation cannot omit
    // a valid mask. Cross-check both storage widths against all masks.
    private static void signedRows(int trial) {
        var random = new Random(128463L + trial);
        int d = 9 + 4 * (trial % 5);
        int n = 8 + 2 * (trial % 3);
        long seed = random.nextInt(1 << n), goal = random.nextInt(1 << n);
        long scale = (trial & 4) == 0 ? 1 : 1L << 28;
        var a = new long[d][n];
        var b = new long[d];
        var price = new long[d];
        Arrays.fill(price, 1);
        for (int j = 0; j < n; j++) {
            for (int r = 0; r < d - 2; r++) {
                long value = scale * (random.nextInt(63) - 31);
                a[r][j] = value;
                a[d - 2][j] -= value;
            }
        }
        // The last row alternates just inside and just outside
        // the 15-bit envelope, with a zero price.
        price[d - 1] = 0;
        a[d - 1][n - 1] = scale * (32767L + (trial & 1));
        for (int r = 0; r < d; r++) b[r] = sum(a[r], goal);
        if ((trial & 2) != 0) {
            b[1] -= scale;
            b[2] += scale;
        }
        long first = -1;
        for (long x = 0; x < (1 << n); x++) {
            int i = 0;
            while (i < d && sum(a[i], x) <= b[i]) i++;
            if (i == d) { first = x; break; }
        }
        int count = 1 << (n / 2);
        long exact = 8192L + d * 1024L + 16L * count + (16L + 2L * d) * (count + 1);
        for (long memory : new long[]{exact, MEMORY}) {
            var budget = new PlanningBudget(0, 1_000_000, memory, () -> false, System::nanoTime);
            try (var cells = CountPackingCells.create(a, b, seed, (1L << n) - 1, price, 0, budget, null)) {
                check(cells != null, "Index unavailable " + trial);
                while (!cells.step()) {}
                check(cells.feasible() == (first >= 0), "Incorrect coverage " + trial);
                if (cells.feasible()) for (int i = 0; i < d; i++)
                    check(sum(a[i], cells.assignment()) <= b[i], "Borrow across rows " + trial);
            }
            check(budget.reservedBytes() == 0, "Retained table " + trial);
        }
    }

    // Unit-price slack can cover the entire nonnegative long range. The
    // right-hand item pays the demand, leaving the first two rows' entire budget.
    private static void maximumGap(long seed) {
        long price = 1L << 16;
        long[][] rows = new long[3][64];
        rows[0][0] = (Long.MAX_VALUE / price + 1) / 2;
        rows[0][2] = rows[0][0] + 1;
        rows[1][0] = price;
        rows[1][1] = price + 1;
        rows[2][32] = -1;
        long[] bounds = {Long.MAX_VALUE / price, Long.MAX_VALUE % price, -1};
        var budget = new PlanningBudget(0, 1_000_000, MEMORY, () -> false, System::nanoTime);
        var ranked = CountPackingSchedule.ranked(64, 2, budget, CountPackingSchedule.Radius.SINGLE);
        try (var search = new CountPackingNeighborhood(rows, bounds, seed, budget,
                1L | (1L << 32), new long[] {price, 1, price}, 1, ranked)) {
            while (!search.step()) {}
            check(search.feasible() && !search.provedInfeasible(), "Unit-price cell wrapped");
            for (int r = 0; r < rows.length; r++)
                check(sum(rows[r], search.assignment()) <= bounds[r], "Invalid boundary witness");
        }
        check(budget.reservedBytes() == 0, "Boundary index leaked");
    }

    private static void pressure() {
        long[][] rows = new long[9][8];
        long[] limits = new long[rows.length], prices = new long[rows.length];
        for (int r = 0; r < rows.length; r++) {
            for (int i = 0; i < rows[r].length; i++) rows[r][i] = (r % 2 == 0 ? 1L : -1L) << i;
            limits[r] = rows[r][5];
            prices[r] = 1;
        }
        // Measure a complete page, then refuse its scratch and its optional packed padding.
        long peak = 0;
        for (int trial = 0; trial < 4; trial++) {
            var b = new PlanningBudget(0, 1_000_000, MEMORY, () -> false, System::nanoTime);
            long free = switch (trial) { case 0 -> MEMORY; case 1 -> 0; case 2 -> peak / 2; default -> peak - 1; };
            long held = b.availableBytes() - free;
            b.reserve(held);
            var previous = b.parked(need -> { throw new AssertionError("Private price index displaced a live search"); });
            try (var search = new CountPackingNeighborhood(rows, limits, 0, b, 15, prices, 1)) {
                while (!search.step()) {}
                check(!search.provedInfeasible(), "Optional cell index claimed a proof");
                if (trial == 0) peak = b.peakBytes();
                if (trial == 0 || trial == 3)
                    check(search.feasible() && search.assignment() == 32, "Lost exact match without packed padding");
                if (free == 0) check(CountPackingSchedule.ranked(64, 4, b) == null, "Unpaid rank window");
            } finally {
                b.parked(previous);
                b.release(held);
            }
            check(b.reservedBytes() == 0 && CountPackingSchedule.ranked(64, 4, b) != null && b.reservedBytes() == 0,
                    "Transient pressure lost the rank window");
        }
    }

    public static void main(String[] args) {
        pressure();
        maximumGap(0);
        maximumGap(1);
        for (int i = 0; i < 96; i++) signedRows(i);
        for (int i = 0; i < 96; i++) exactFace(i % 3 == 0 ? 64 : 8 + (i % 7) * 2, i % 2 == 0 ? 1L << 30 : 1, i);
        declined(1024, 1);
        declined(MEMORY, Long.MAX_VALUE);
        cancelled();
        System.out.println("Price-cell matching and witness-only boundary passed");
    }
}
