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

    public static void main(String[] args) {
        for (int i = 0; i < 96; i++) exactFace(i % 3 == 0 ? 64 : 8 + (i % 7) * 2, i % 2 == 0 ? 1L << 30 : 1, i);
        declined(1024, 1);
        declined(MEMORY, Long.MAX_VALUE);
        cancelled();
        System.out.println("Price-cell matching and witness-only boundary passed");
    }
}
