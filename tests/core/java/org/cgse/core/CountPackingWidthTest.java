// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;

import org.cgse.core.CountPackingValues.Width;

/** Word widths are determined before memory admission. */
public final class CountPackingWidthTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    // Each digit is bounded from both sides. The lower bound is
    // -digit * unit + (unit - 1), so truncation towards zero is wrong.
    // With all eight choices free each target has exactly one mask.
    private static void scaledRows() {
        long[] units = {50_000, 100_003, 1L << 31, 1L << 40};
        long[][] a = new long[8][8];
        long[] price = new long[8];
        Arrays.fill(price, 1);
        for (int i = 0; i < 4; i++) {
            a[2 * i][i] = units[i];
            a[2 * i][i + 4] = 2 * units[i];
            a[2 * i + 1][i] = -units[i];
            a[2 * i + 1][i + 4] = -2 * units[i];
        }
        for (int target = 0; target < 256; target++) {
            var budget = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
            long[] b = new long[8];
            for (int i = 0; i < 4; i++) {
                int digit = ((target >> i) & 1) + 2 * ((target >> (i + 4)) & 1);
                b[2 * i] = units[i] * digit;
                b[2 * i + 1] = -units[i] * digit + units[i] - 1;
            }
            for (int seed : new int[]{0, 255, target ^ 83}) {
                try (var cells = CountPackingCells.create(a, b, seed, 255, price, 3, budget, null)) {
                    check(cells != null);
                    while (!cells.step()) {}
                    check(cells.feasible() && cells.assignment() == target);
                }
                check(budget.reservedBytes() == 0);
            }
        }
        // The first allocation fits, but the rest of the index does not.
        var denied = new PlanningBudget(0, 100_000, 16_700, () -> false, System::nanoTime);
        check(CountPackingCells.create(a, new long[8], 0, 255, price, 3, denied, null) == null);
        check(denied.reservedBytes() == 0);
        var limited = new PlanningBudget(0, 9, 1L << 20, () -> false, System::nanoTime);
        try {
            CountPackingCells.create(a, new long[8], 0, 255, price, 3, limited, null);
            throw new AssertionError("unmetered compression");
        } catch (PlanningBudget.Exhausted expected) {
            check(limited.reservedBytes() == 0);
        }
    }

    public static void main(String[] args) {
        scaledRows();
        var budget = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        long[][] rows = {{-32766, 1, 1, Integer.MAX_VALUE - 32768L, -1}, {0, 0, -1, -2, 3}};
        check(CountPackingValues.width(rows, 0, 2, budget) == Width.SHORT);
        check(CountPackingValues.width(rows, 0, 3, budget) == Width.INT);
        check(CountPackingValues.width(rows, 0, 4, budget) == Width.INT);
        check(CountPackingValues.width(rows, 0, 5, budget) == Width.LONG);
        check(CountPackingValues.width(rows, 4, 5, budget) == Width.SHORT);
        rows[1][4] = Long.MIN_VALUE;
        check(CountPackingValues.width(rows, 4, 5, budget) == Width.LONG);
        for (var width : Width.values()) {
            long max = switch (width) {
                case SHORT -> Short.MAX_VALUE;
                case INT -> Integer.MAX_VALUE;
                case LONG -> Long.MAX_VALUE;
            };
            var stored = new CountPackingValues(7, width);
            long[] source = {0, max, -1 - max, 0, -1, 1, 0};
            stored.put(source, 1, 2, 5);
            long[] copy = new long[source.length];
            stored.copy(2, copy, 1, 5);
            check(Arrays.equals(source, copy));
            if (width != Width.LONG) {
                try {
                    stored.set(0, max + 1);
                    throw new AssertionError("Out-of-range value truncated");
                } catch (ArithmeticException expected) {
                    check(stored.get(0) == 0);
                }
            }
        }
    }
}
