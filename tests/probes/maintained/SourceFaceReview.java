// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from SourceFaceReview-3d10f2ad5722. The original is archived in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public final class SourceFaceReview {
    public static void main(String[] args) {
        for (int sample = 0; sample < 2000; sample++) {
            var scale = BigInteger.ONE.shiftLeft(sample % 160);
            var twice = scale.multiply(BigInteger.TWO);
            var rows = List.of(
                    new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE, 1, BigInteger.ONE), twice),
                    new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(), 1, BigInteger.ONE.negate()), scale.negate()),
                    new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(), 1, BigInteger.TWO.negate()), twice.shiftLeft(1).negate()));
            var lo = new BigInteger[]{BigInteger.ZERO, BigInteger.ZERO};
            var hi = new BigInteger[]{twice, twice};
            var budget = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
            // x+y <= 2s and x+2y >= 4s force x=0, y=2s. In particular
            // the trial x+y=s is impossible and cannot close the parent.
            try (var faces = new CountQuickSolve.SourceFaces(rows, lo, hi, budget)) {
                while (!faces.step()) {
                    if (faces.counts() != null) throw new AssertionError("Unsettled face");
                }
                var result = faces.counts();
                if (result == null || !Arrays.equals(result, new BigInteger[]{BigInteger.ZERO, twice}))
                    throw new AssertionError("Lost upper face " + sample);
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Face leak");
        }
    }
}
