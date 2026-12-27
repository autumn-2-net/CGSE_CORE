// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static java.math.BigInteger.*;

public final class StockBoundaryTest {
    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 16L << 20, () -> false,
                System::nanoTime, true);
        for (var factor : List.of(ONE, valueOf(7), ONE.shiftLeft(181))) {
            pivot(budget, factor, true);
            pivot(budget, factor, false);
            for (int other = 0; other <= 1; other++) {
                shortPort(budget, factor, other);
            }
        }
        for (int d : new int[] {5, 7}) {
            singleton(budget, d, d - 1);
            singleton(budget, d, d);
            singleton(budget, d, 2L * d - 1);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("stock boundary leaked");
    }

    // The mandatory run overdrew R. The transfer x can spend an
    // existing buffer instead of drawing more R. Include the case where
    // the debit is shared by another unconstrained consumer.
    private static void shortPort(PlanningBudget budget, BigInteger scale, int other) {
        try (var b = new CountBalance(2 + other, budget)) {
            b.begin(false, TWO);
            b.add(0, ONE);
            b.end();
            b.begin(true, scale.negate());
            b.add(0, scale.negate());
            b.add(1, scale.negate());
            if (other != 0) b.add(2, scale.negate());
            b.end();
            b.begin(true, ONE, true, ONE);
            b.add(1, ONE);
            b.end();
            while (!b.step(1)) budget.check();
            var counts = b.point();
            if (counts == null || !TWO.equals(counts[0]) || !ZERO.equals(counts[1]))
                throw new AssertionError("spent an overdrawn port");
        }
    }

    // Two active equalities force (x,z)=(2,1). Retaining the whole
    // buffer would require 4y=11. Spending three units permits y=2.
    private static void pivot(PlanningBudget budget, BigInteger factor, boolean spend) {
        try (var balance = new CountBalance(3, budget)) {
            for (int h : new int[] {3, 5}) {
                balance.begin(false, valueOf(h + 4));
                balance.add(0, TWO);
                balance.add(1, valueOf(h));
                balance.end();
            }
            balance.begin(true, ZERO, true, spend ? factor.multiply(valueOf(3)) : null);
            balance.add(0, factor.multiply(valueOf(-5)));
            balance.add(1, factor.negate());
            balance.add(2, factor.shiftLeft(2));
            balance.end();
            while (!balance.step(1)) {}
            var point = balance.point();
            if (point == null || !TWO.equals(point[0]) || !ONE.equals(point[1]))
                throw new AssertionError("lost the fixed columns");
            if (balance.usedReserve() != spend || (spend ? !TWO.equals(point[2]) : point[2] != null))
                throw new AssertionError("wrong transfer boundary");
        }
    }

    // For d=5 or 7 an odd block that repeats at least twice can only
    // be a single share. One firing of pack per share is all the raw
    // stock permits. Hence exactly one unit of X per share is required.
    private static void singleton(PlanningBudget budget, int d, long held) {
        var target = new BalancedFlow.Material<>("T");
        target.term(0, ONE);
        var x = new BalancedFlow.Material<>("X");
        x.term(0, valueOf(-3));
        x.term(1, TWO);
        var raw = new BalancedFlow.Material<>("R");
        raw.raw = true;
        raw.term(1, TWO.negate());
        try (var basis = new CountDualTableau(2, budget);
             var scale = new CountPeriodScale<>(List.of(target, x, raw), 2,
                     Map.of("X", held, "R", 2L * d), valueOf(d), Map.of(), Map.of(), List.of(), budget, basis)) {
            while (!scale.step()) budget.check();
            if (scale.found() != (held >= d)) throw new AssertionError("wrong unit threshold " + held);
            if (scale.found() && (!scale.count(0).equals(valueOf(d)) || !scale.count(1).equals(valueOf(d))))
                throw new AssertionError("wrong lift");
        }
    }
}
