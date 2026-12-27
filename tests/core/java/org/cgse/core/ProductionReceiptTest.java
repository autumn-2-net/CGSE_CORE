// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Conditional replay must preserve gross production evidence when net gain alone is inconclusive. */
public final class ProductionReceiptTest {
    private static void verify(long output, long goal, long initial, ForceCraftProof.Outcome expected) {
        var r = MissingMaterialExpansionTest.recipe("loop", Map.of("G", 1L), Map.of("G", output));
        var p = new GraphPlan<>("G", goal, false, new PlanStep.Batch("loop", 1), Map.of("loop", r),
                Map.of("G", initial), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(p);
        for (boolean full : new boolean[]{true, false}) {
            var b = MissingMaterialExpansionTest.budget(100_000);
            try (var v = full ? new PlanVerification<>(p, b) : PlanVerification.delivery(p, b, true)) {
                while (!v.step()) {}
                try (var proof = new ForceCraftProof<>(p, v, Map.of(), b)) {
                    while (!proof.step()) {}
                    if (proof.outcome() != expected || proof.proved() != (expected == ForceCraftProof.Outcome.PROVED))
                        throw new AssertionError("forced output " + proof.outcome());
                }
                if (full || output > 1 && output - 1 < goal) {
                    if (!v.physicalProduced("G").equals(BigInteger.valueOf(output)) ||
                            !v.patternCounts().equals(Map.of("loop", BigInteger.ONE)))
                        throw new AssertionError("gross output or multiplicity lost");
                } else {
                    try {
                        v.physicalProduced("G");
                        throw new AssertionError("unexpected optional gross pass");
                    } catch (IllegalStateException omitted) {
                        if (!omitted.getMessage().contains("not requested")) throw omitted;
                    }
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("production evidence leaked");
        }
    }

    public static void main(String[] args) {
        verify(2, 1, 1, ForceCraftProof.Outcome.PROVED);
        verify(2, 2, 1, ForceCraftProof.Outcome.PROVED);
        verify(2, 3, 2, ForceCraftProof.Outcome.OUTPUT_SHORTFALL);
        verify(1, 1, 1, ForceCraftProof.Outcome.NON_PRODUCTIVE);
    }
}
