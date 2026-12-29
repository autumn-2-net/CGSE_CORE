// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Map;

/** Nonnegative-only simplex must not refute a signed auxiliary domain. */
public final class CountObbtScopeTest {
    public static void main(String[] args) {
        for (int n : new int[]{1, 67}) for (boolean signed : new boolean[]{false, true}) {
            var b = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
            var row = new ExactLinearProgram.Constraint(Map.of(n - 1, BigInteger.ONE), BigInteger.ONE.negate());
            var lo = new BigInteger[n];
            java.util.Arrays.fill(lo, BigInteger.ZERO);
            var hi = lo.clone();
            lo[n - 1] = signed ? BigInteger.ONE.negate() : BigInteger.ZERO;
            hi[n - 1] = signed ? BigInteger.ZERO : BigInteger.ONE;
            var rows = java.util.Collections.nCopies(n == 1 ? 1 : 277, row);
            try (var obbt = new CountObbt(rows, lo, hi, null, b)) {
                while (!obbt.step()) {}
                // x<=-1 admits x=-1 in [-1,0], but has no solution in [0,1].
                if (obbt.infeasible() == signed) throw new AssertionError("invalid LP scope " + signed + " width " + n);
            } finally {
                if (b.reservedBytes() != 0) throw new AssertionError("leak");
            }
        }
    }
}
