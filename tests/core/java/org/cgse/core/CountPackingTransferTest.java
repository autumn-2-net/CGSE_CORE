// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Objects;
import java.util.Random;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Literal oracle for exchanges that move one paid right bit into the left index. */
public final class CountPackingTransferTest {
    private static final long MEMORY = 32L << 20;
    private static final CountPackingNeighborhood.Mode OLD = CountPackingNeighborhood.Mode.EXCHANGE_ROUNDING_WIDE;
    private static final CountPackingNeighborhood.Mode EXTENDED = CountPackingNeighborhood.Mode.EXCHANGE_ROUNDING_TRANSFER;

    public static void main(String[] args) {
        for (int trial = 0; trial < 256; trial++) {
            var random = new Random(573019L + trial);
            int n = 6 + trial % 9, m = 1 + trial % 5;
            long seed = random.nextInt(1 << n), flexible = random.nextInt(1 << n);
            var rows = new long[m][n];
            var bounds = new long[m];
            int planted = random.nextInt(1 << n);
            for (int r = 0; r < m; r++) {
                for (int i = 0; i < n; i++) {
                    rows[r][i] = random.nextInt(41) - 20;
                    if ((planted & (1 << i)) != 0) bounds[r] += rows[r][i];
                }
                bounds[r] += random.nextInt(7) - 3;
            }
            boolean expected = false;
            for (int x = 0; x < 1 << n; x++) {
                if (inside(n, x ^ seed, flexible) && valid(rows, bounds, x)) { expected = true; break; }
            }
            Long found = solve(rows, bounds, seed, flexible, EXTENDED, budget(MEMORY));
            check((found != null) == expected, "Wrong feasibility at trial " + trial);
            if (found != null) check(inside(n, found ^ seed, flexible) && valid(rows, bounds, found),
                    "Invalid assignment at trial " + trial);
        }
        boundaries();
        System.out.println("Packing transfer passed 256 literal neighborhoods, signed long values and lifecycle checks");
    }

    private static boolean inside(int n, long changed, long flexible) {
        long left = (1L << (n / 2)) - 1;
        long paid = changed & ~flexible;
        int a = Long.bitCount(paid & left), b = Long.bitCount(paid & ~left);
        if (a <= 2 && b <= 2) return true;
        long first = Long.lowestOneBit(~left & ~flexible);
        return flexible != 0 && a <= 1 && b == 3 && (paid & first) != 0;
    }

    private static boolean valid(long[][] rows, long[] bounds, long x) {
        for (int r = 0; r < rows.length; r++) {
            long sum = 0;
            for (int i = 0; i < rows[r].length; i++) if ((x & (1L << i)) != 0) sum += rows[r][i];
            if (sum > bounds[r]) return false;
        }
        return true;
    }

    private static void boundaries() {
        // One paid left bit and three paid right bits, including the sign bit.
        // The transferred coefficient alone exceeds the compact table range.
        var rows = new long[1][64];
        rows[0][1] = rows[0][47] = rows[0][63] = -1;
        rows[0][32] = -(1L << 40);
        long[] bounds = {-(1L << 40) - 3};
        long wanted = 2L | (1L << 32) | (1L << 47) | Long.MIN_VALUE;
        check(solve(rows, bounds, 0, 1, OLD, budget(MEMORY)) == null, "Legacy face changed");
        Long found = solve(rows, bounds, 0, 1, EXTENDED, budget(MEMORY));
        check(found != null && (found & ~1L) == wanted, "Lost the disjoint triple");
        // Only counting the same right bit twice could satisfy this bound.
        bounds[0]--;
        check(solve(rows, bounds, 0, 1, EXTENDED, budget(MEMORY)) == null, "Duplicate payment");

        bounds[0] += 2;
        var old = budget(MEMORY);
        Long ordinary = solve(rows, bounds, 0, 1, OLD, old);
        check(ordinary != null && Objects.equals(ordinary,
                solve(rows, bounds, 0, 1, EXTENDED, budget(old.peakBytes()))), "Tight memory lost the original table");
        check(solve(rows, bounds, 0, 1, EXTENDED, budget(1)) == null, "Refused reservation succeeded");
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_000_000, MEMORY, stop::get, System::nanoTime);
        try (var search = new CountPackingNeighborhood(rows, bounds, 0, budget, EXTENDED, 1)) {
            check(!search.step(), "Missing retained table");
            stop.set(true);
            try { search.step(); throw new AssertionError("Cancellation ignored"); }
            catch (CancellationException expected) { /* expected */ }
        }
        check(budget.reservedBytes() == 0, "Cancelled reservation leaked");
    }

    private static PlanningBudget budget(long memory) {
        return new PlanningBudget(0, 20_000_000, memory, () -> false, System::nanoTime);
    }

    private static Long solve(long[][] rows, long[] bounds, long seed, long flexible,
                              CountPackingNeighborhood.Mode mode, PlanningBudget budget) {
        try (var search = new CountPackingNeighborhood(rows, bounds, seed, budget, mode, flexible)) {
            while (!search.step()) {}
            check(!search.provedInfeasible(), "Private exchange exported a proof");
            return search.feasible() ? search.assignment() : null;
        } finally { check(budget.reservedBytes() == 0, "Exchange reservation leaked"); }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
