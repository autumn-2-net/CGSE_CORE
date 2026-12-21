// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;

import static java.math.BigInteger.*;

/** A paid input is an alternative to manufacturing. Preserve both integer choices. */
public final class CountCreditFloorTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 8L << 20, () -> false, System::nanoTime, true);
    }

    public static void main(String[] args) {
        for (int cap = 0; cap <= 3; cap++) {
            for (int demand = 1; demand <= 8; demand++) {
                conditional(valueOf(demand), valueOf(cap));
                conditional(ONE.shiftLeft(150).add(valueOf(demand)), ONE.shiftLeft(149).add(valueOf(cap)));
            }
        }
        cover(1);
        cover(2);
    }

    // x + purchase >= need, x <= 2*y, y <= cap. Eliminating x
    // exposes an apparent sole producer y alongside the purchase.
    // Moving y's origin unconditionally can remove the optimum.
    private static void conditional(BigInteger need, BigInteger cap) {
        var b = budget();
        try (var t = new CountDualTableau(3, b)) {
            t.begin(need.negate());
            t.term(0, ONE);
            t.purchase(2);
            t.end();
            t.begin(ZERO);
            t.term(1, TWO);
            t.term(0, ONE.negate());
            t.end();
            t.begin(cap);
            t.term(1, ONE.negate());
            t.end();
            while (!t.step() && b.searchWork() < 4096) {}
            var expected = need.subtract(cap.shiftLeft(1)).max(ZERO);
            if (!t.attained() || !t.count(2).equals(expected) ||
                    t.count(0).add(expected).compareTo(need) < 0 ||
                    t.count(0).compareTo(t.count(1).shiftLeft(1)) > 0 ||
                    t.count(1).compareTo(cap) > 0)
                throw new AssertionError("lost purchase for " + need + ", cap " + cap);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("conditional leak");
    }

    // Force one purchase. A separate wide deficit has a half-integral
    // first step. If the old row stays ahead of its own rounded cover,
    // the identical cover can be inserted forever without a pivot.
    private static void cover(int cap) {
        var b = budget();
        try (var t = new CountDualTableau(11, b)) {
            t.begin(ONE.negate());
            t.purchase(9);
            t.end();
            t.begin(valueOf(-3));
            t.term(0, TWO);
            t.purchase(10);
            for (int i = 1; i <= 8; i++) t.term(i, ONE.negate());
            t.end();
            for (int i = 1; i <= 8; i++) {
                t.begin(valueOf(cap));
                t.term(0, ONE.negate());
                t.term(i, ONE.negate());
                t.end();
            }
            while (!t.step() && b.searchWork() < 4096) {}
            if (!t.attained() || !t.count(9).equals(ONE) ||
                    !t.count(10).equals(cap == 1 ? ONE : ZERO) ||
                    !t.count(0).equals(valueOf(cap)))
                throw new AssertionError("cover stalled for cap " + cap + " after " +
                        t.cuts() + " cuts and " + t.pivots() + " pivots");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("cover leak");
    }
}
