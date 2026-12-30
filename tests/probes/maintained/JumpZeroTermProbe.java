// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** An explicit zero must not be used as a repair direction. */
public final class JumpZeroTermProbe {
    public static void main(String[] args) {
        for (long sign : new long[]{1, -1}) {
            var b = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(0, BigInteger.ZERO);
            terms.put(1, BigInteger.valueOf(sign));
            var rows = List.of(new ExactLinearProgram.Constraint(terms, BigInteger.ONE.negate()));
            BigInteger[] low = {BigInteger.ZERO, BigInteger.ZERO};
            BigInteger[] high = {BigInteger.TEN, BigInteger.TEN};
            var point = new CountJumpActivity(rows, low, high, b, null);
            try (var walk = new CountJump(point)) {
                CountFrontierChecks.finish(b, 4096, walk::step);
                if (point.movable.get(0) || !point.movable.get(1) || (walk.counts() != null) != (sign < 0))
                    throw new AssertionError("Incorrect zero-term repair");
                if (walk.counts() != null) HistoricalCountAssertions.verify(rows, low, high, walk.counts());
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Leak");
        }
        System.out.println("PASS zero-term perturbation and feasible twin");
    }
}
