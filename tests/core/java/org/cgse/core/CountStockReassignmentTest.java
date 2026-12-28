// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.valueOf;

/** Every bar produces a private plate and three products for exactly one of two lines. */
public final class CountStockReassignmentTest {
    private static final int[][] RATES = {
            {1, 1, 2}, {2, 1, 1}, {1, 2, 2}, {2, 3, 2}, {3, 1, 1}, {2, 2, 3},
            {1, 1, 3}, {2, 2, 1}, {1, 2, 1}, {2, 1, 3}, {3, 2, 2}, {1, 3, 1}
    };
    private static final int[] LEFT = {6, 10, 6};
    private final List<BalancedFlow.Material<String>> rows = new ArrayList<>();
    private final Map<String, Long> stock = new LinkedHashMap<>();

    private BalancedFlow.Material<String> row(String name, int finishChange) {
        var row = new BalancedFlow.Material<>(name);
        row.index = rows.size();
        rows.add(row);
        if (finishChange != 0) row.term(0, valueOf(finishChange));
        return row;
    }

    CountStockReassignmentTest() {
        row("kit", 1);
        for (int i = 0; i < RATES.length; i++) {
            var plate = row("plate" + i, -1);
            plate.term(2 * i + 1, ONE);
            plate.term(2 * i + 2, ONE);
        }
        for (int k = 0; k < LEFT.length; k++) {
            int total = 0;
            for (var parts : RATES) total += parts[k];
            var left = row("left" + k, -LEFT[k]);
            var right = row("right" + k, LEFT[k] - total);
            for (int i = 0; i < RATES.length; i++) {
                left.term(2 * i + 1, valueOf(RATES[i][k]));
                right.term(2 * i + 2, valueOf(RATES[i][k]));
            }
        }
        for (int i = 0; i < RATES.length; i++) {
            var bar = row("bar" + i, 0);
            bar.raw = true;
            bar.term(2 * i + 1, ONE.negate());
            bar.term(2 * i + 2, ONE.negate());
            stock.put(bar.key, 1L);
        }
    }

    CountSplitRepair<String> start(PlanningBudget budget) {
        return CountSplitRepair.stock(rows, stock, 1 + 2 * RATES.length, ONE, budget);
    }

    // All upstream operations consume distinct stock. Processing every bar
    // once gives all plates. The right line gets the complement of the left.
    static void verify(BigInteger[] counts) {
        if (counts == null || !ONE.equals(counts[0])) throw new AssertionError("No stock proposal");
        int[] made = new int[LEFT.length];
        for (int i = 0; i < RATES.length; i++) {
            var a = counts[2 * i + 1];
            var b = counts[2 * i + 2];
            if (a.signum() < 0 || b.signum() < 0 || !ONE.equals(a.add(b)))
                throw new AssertionError("Unfunded bar " + i);
            if (ONE.equals(a)) for (int k = 0; k < LEFT.length; k++) made[k] += RATES[i][k];
        }
        if (!Arrays.equals(made, LEFT)) throw new AssertionError("Unfilled station");
    }

    public static void main(String[] args) {
        var factory = new CountStockReassignmentTest();
        var budget = new PlanningBudget(0, 100_000, () -> false);
        try (var stock = factory.start(budget)) {
            while (!stock.step()) {}
            verify(stock.point());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked stock trial");
    }
}
