// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;

import static java.math.BigInteger.*;

/** Cross-check the single-word hot paths against exact arithmetic at their boundaries. */
public final class ExactBatchAccountingTest {
    public static void main(String[] args) {
        var max = valueOf(Long.MAX_VALUE);
        var min = valueOf(Long.MIN_VALUE);
        var wide = ONE.shiftLeft(153);
        var values = List.of(wide.negate(), min.subtract(ONE), min, min.add(ONE),
                valueOf(-3), TWO.negate(), ONE.negate(), ZERO, ONE, TWO, valueOf(7),
                ONE.shiftLeft(32), max.subtract(ONE), max, max.add(ONE), wide);
        for (var a : values) for (var b : values) {
            if (b.signum() <= 0) continue;
            var floor = CheckedAmounts.floorDiv(a, b);
            var rest = a.subtract(floor.multiply(b));
            if (rest.signum() < 0 || rest.compareTo(b) >= 0) throw new AssertionError(List.of(a, b));
        }
        for (var a : values) for (var b : values) for (var c : values) {
            var expected = a.add(b.multiply(c));
            if (!ExactAmounts.addProduct(a, b, c).equals(expected))
                throw new AssertionError(List.of(a, b, c));
            if (b.bitLength() <= 63 && c.bitLength() <= 63 &&
                    !ExactAmounts.addProduct(a, b.longValue(), c.longValue()).equals(expected))
                throw new AssertionError(List.of(a, b, c));
            if (a.signum() < 0 || b.signum() < 0 || a.compareTo(b) < 0) continue;
            for (BigInteger limit : values) {
                if (limit.signum() < 0) continue;
                var lots = c.signum() >= 0 ? limit : limit.min(a.subtract(b).divide(c.negate()).add(ONE));
                if (!SequenceSummary.batchLimit(limit, a, b, c).equals(lots))
                    throw new AssertionError(List.of(limit, a, b, c));
            }
        }
        System.out.println("ExactBatchAccountingTest passed");
    }
}
