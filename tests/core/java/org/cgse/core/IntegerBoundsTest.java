// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Random;

import static java.math.BigInteger.*;

/** Check the defining inequalities independently of quotient, remainder and sign normalization. */
public final class IntegerBoundsTest {
    private static void check(boolean condition) {
        if (!condition) throw new AssertionError("Integer domain mismatch");
    }

    private static void division(BigInteger n, BigInteger d) {
        var lo = IntegerBounds.floor(n, d);
        var hi = IntegerBounds.ceil(n, d);
        var left = n.subtract(lo.multiply(d));
        var right = hi.multiply(d).subtract(n);
        for (var gap : new BigInteger[]{left, right}) {
            check(gap.signum() == 0 || gap.signum() == d.signum());
            check(gap.abs().compareTo(d.abs()) < 0);
        }
        check(lo.equals(hi) || hi.equals(lo.add(ONE)));
    }

    private static void projection(int a, int b, int l, Integer u, PlanningBudget budget) {
        BigInteger[] low = {valueOf(-22)}, high = {valueOf(27)};
        IntegerBounds.intersect(low, high, 0, valueOf(a), valueOf(b),
                valueOf(l), u == null ? null : valueOf(u), budget);
        int start = low[0].intValueExact(), end = high[0].intValueExact();
        for (int y = -32; y <= 32; ++y) {
            int x = a * y + b;
            boolean inside = y >= -22 && y <= 27 && x >= l && (u == null || x <= u);
            check(inside == (start <= y && y <= end));
        }
    }

    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 2_000_000, 16L << 20, () -> false, System::nanoTime);
        for (int a = -9; a <= 9; a++) if (a != 0)
            for (int b = -10; b <= 10; b++)
                for (int l = -15; l <= 15; l++) {
                    projection(a, b, l, null, budget);
                    projection(a, b, l, l, budget);
                    projection(a, b, l, l + 4, budget);
                    projection(a, b, l, l - 2, budget);
                }
        var values = new BigInteger[]{valueOf(Long.MIN_VALUE), valueOf(Long.MAX_VALUE),
                valueOf(-2), ONE.negate(), ZERO, ONE, TWO, ONE.shiftLeft(63), ONE.shiftLeft(130).add(ONE)};
        for (var n : values) for (var d : values) if (d.signum() != 0) division(n, d);
        var random = new Random(432109);
        for (int i = 0; i < 3000; i++) {
            var n = new BigInteger(2048, random);
            var d = new BigInteger(1 + random.nextInt(2048), random).add(ONE);
            division(random.nextBoolean() ? n.negate() : n, random.nextBoolean() ? d.negate() : d);
        }
        for (int i = -8; i <= 8; i++) for (int j = -8; j <= 8; j++) {
            check(IntegerBounds.consecutive(valueOf(i), valueOf(j)) == (j == i + 1));
            check(IntegerBounds.binary(valueOf(i), valueOf(j)) == (i >= 0 && i <= j && j <= 1));
        }
        check(!IntegerBounds.binary(ZERO, null) && !IntegerBounds.consecutive(ZERO, null));
        check(CheckedAmounts.ceilDiv(valueOf(-8), valueOf(3)).equals(ZERO));
        check(IntegerBounds.ceil(valueOf(-8), valueOf(3)).equals(valueOf(-2)));
        check(budget.reservedBytes() == 0);
    }
}
