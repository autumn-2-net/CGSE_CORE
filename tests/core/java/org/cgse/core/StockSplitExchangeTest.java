// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Keep the two legal simultaneous transfers before rerouting either of them. */
public final class StockSplitExchangeTest {
    private static BalancedFlow.Material<String> row(String key, int... coefficients) {
        var material = new BalancedFlow.Material<>(key);
        for (int i = 0; i < coefficients.length; i++)
            if (coefficients[i] != 0) material.terms.put(i, BigInteger.valueOf(coefficients[i]));
        return material;
    }

    private static void order(long work) {
        var rows = List.of(
                row("sale", 1),
                row("f", 0, -1, -1),
                row("g", 0, 0, 0, -1, -1),
                row("h", 0, 0, 0, 0, 0, -1, -1),
                row("x", -4, 0, 1, 3, 0, 0, 0),
                row("y", -10, 0, 4, 4, 0, 0, 1),
                row("u", -3, 1, 0, 0, 3, 0, 0),
                row("v", -14, 4, 0, 0, 4, 1, 0));
        for (int i = 1; i <= 3; i++) rows.get(i).raw = true;
        var stock = Map.of("f", 4L, "g", 1L, "h", 4L);
        var budget = new PlanningBudget(0, work, work, 8192, 1L << 20, () -> false, System::nanoTime, true);
        try (var repair = CountSplitRepair.stock(rows, stock, 7, BigInteger.ONE, budget)) {
            if (repair == null) throw new AssertionError("no stock proposal");
            while (!repair.step()) {}
            var point = repair.point();
            if (point == null || !point[0].equals(BigInteger.ONE)) throw new AssertionError("missing sale");
            // Replay the six primitive operations against physical stock before the sale.
            int[] raw = {4, 1, 4};
            int x = 0, y = 0, u = 0, v = 0;
            for (int i = 1; i <= 6; i++) {
                int runs = point[i].intValueExact();
                if (runs < 0 || (raw[(i - 1) / 2] -= runs) < 0) throw new AssertionError("raw overdraft");
                switch (i) {
                    case 1 -> { u += runs; v += 4 * runs; }
                    case 2 -> { x += runs; y += 4 * runs; }
                    case 3 -> { x += 3 * runs; y += 4 * runs; }
                    case 4 -> { u += 3 * runs; v += 4 * runs; }
                    case 5 -> v += runs;
                    case 6 -> y += runs;
                }
            }
            if (x != 4 || y != 10 || u != 3 || v != 14 || raw[0] + raw[1] + raw[2] != 0)
                throw new AssertionError("sale cannot consume exactly the available products");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("retained exchange workspace");
        }
    }

    public static void main(String[] args) {
        order(450);
        order(130_000);
    }
}
