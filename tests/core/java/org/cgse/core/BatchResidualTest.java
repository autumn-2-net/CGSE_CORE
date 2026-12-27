// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.Random;
import java.util.concurrent.CancellationException;

/** Compare every sum with independent subsets, including debit failures during restoration. */
public final class BatchResidualTest {
    private static final class Inventory implements BatchResidual.Lots {
        final ArrayDeque<Integer> held = new ArrayDeque<>();
        final long[] units;
        final int[] heat;
        int room;
        long free = 1 << 20;
        boolean refused;

        Inventory(long[] units, int[] heat, int room) {
            this.units = units;
            this.heat = heat;
            this.room = room;
        }
        @Override public long units(int i) { return units[i]; }
        @Override public boolean take(int i) {
            if (held.contains(i)) throw new AssertionError("Repeated one-use producer");
            if (heat[i] > room) return false;
            room -= heat[i];
            held.push(i);
            return true;
        }
        @Override public void undo(int i) {
            if (held.pop() != i) throw new AssertionError("Wrong backtrack");
            room += heat[i];
        }
        @Override public boolean reserve(long bytes) {
            if (bytes < 0) throw new AssertionError("Wrapped byte count");
            if (bytes > free) {
                refused = true;
                return false;
            }
            free -= bytes;
            return true;
        }
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime);
    }

    private static boolean run(Inventory stock, long demand, long min, long max) {
        long initial = stock.room;
        var search = new BatchResidual(demand, stock, stock.units.length, min, max, 1, 1,
                2L * stock.units.length, budget());
        while (!search.step()) {}
        if (!search.matched()) return false;
        for (int i : stock.held) {
            initial -= stock.heat[i];
            demand = Math.subtractExact(demand, stock.units[i]);
        }
        if (demand != 0 || initial < 0 || initial != stock.room)
            throw new AssertionError("Unfunded result");
        return true;
    }

    private static void oracle() {
        var rng = new Random(719238);
        for (int k = 0; k < 32; k++) {
            int n = 4 + rng.nextInt(6), capacity = 2 + rng.nextInt(18);
            long[] units = new long[n];
            int[] heat = new int[n];
            units[0] = 1;
            int total = 0;
            for (int i = 0; i < n; i++) {
                if (i > 0) units[i] = 1 + rng.nextInt(12);
                heat[i] = 1 + rng.nextInt(7);
                total += (int) units[i];
            }
            boolean[] paid = new boolean[total + 1];
            for (int set = 0; set < 1 << n; set++) {
                int cost = 0, output = 0;
                for (int i = 0; i < n; i++) if ((set & (1 << i)) != 0) {
                    cost += heat[i];
                    output += (int) units[i];
                }
                if (cost <= capacity) paid[output] = true;
            }
            for (int d = 1; d <= total; d++) {
                if (run(new Inventory(units, heat, capacity), d, 1, 12) != paid[d])
                    throw new AssertionError("Instance " + k + " amount " + d);
            }
        }
    }

    private static void offset() {
        long b = Long.MAX_VALUE / 4 - 10;
        long[] units = { b, b + 4, b + 5, b + 1, b + 3, b + 2 };
        int[] heat = { 1, 4, 5, 2, 1, 3 };
        if (!run(new Inventory(units, heat, 4), 3 * b + 4, b, b + 5))
            throw new AssertionError("Only the 0+1+3 exchange is affordable");
        if (run(new Inventory(units, heat, 3), 3 * b + 4, b, b + 5))
            throw new AssertionError("Used unavailable stock");
        var limited = new Inventory(units, heat, 4);
        limited.free = 0;
        if (run(limited, 3 * b + 4, b, b + 5) || !limited.refused)
            throw new AssertionError("Unreserved search");
        var budget = budget();
        var trial = new BatchResidual(3 * b + 4, new Inventory(units, heat, 4),
                units.length, b, b + 5, 1, 1, 12, budget);
        trial.step();
        budget.cancel();
        try {
            trial.step();
            throw new AssertionError("Cancellation lost");
        } catch (CancellationException expected) { }
    }

    public static void main(String[] args) {
        oracle();
        offset();
        System.out.println("Exact lot recovery passed");
    }
}
