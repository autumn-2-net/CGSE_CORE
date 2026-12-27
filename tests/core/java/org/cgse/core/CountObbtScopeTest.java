// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Nonnegative-only simplex must not refute a signed auxiliary domain. */
public final class CountObbtScopeTest {
    public static void main(String[] args) {
        for (var mode : args.length == 0 ? new String[]{"unsigned", "signed", "unsignedold", "signedold"} : args) {
            boolean signed = mode.startsWith("signed");
            var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false,
                    System::nanoTime, !mode.endsWith("old"));
            var row = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ONE.negate());
            var lo = new BigInteger[]{signed ? BigInteger.ONE.negate() : BigInteger.ZERO};
            var hi = new BigInteger[]{signed ? BigInteger.ZERO : BigInteger.ONE};
            try (var obbt = new CountObbt(List.of(row), lo, hi, null, b)) {
                while (!obbt.step()) {}
                // x<=-1 admits x=-1 in [-1,0], but has no solution in [0,1].
                if (obbt.infeasible() == signed) throw new AssertionError("invalid LP scope " + mode);
            } finally {
                if (b.reservedBytes() != 0) throw new AssertionError("leak");
            }
        }
    }
}
