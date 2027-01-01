// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A frozen finite FULL model can still replay a word visible at an early close. */
public final class CapturedLiveCertificateTest {
    private static final long WORK = 2_000_000, MEMORY = 64L << 20;

    private static CapturedRecipe.Input<String> input(String key, long n) {
        var stack = new CapturedRecipe.Amount<>(key, 1);
        return new CapturedRecipe.Input<>(n, List.of(new CapturedRecipe.Candidate<>(stack, null, false)));
    }

    private static void check(boolean early) {
        var budget = new PlanningBudget(0, WORK, WORK, 8192, MEMORY, () -> false, System::nanoTime);
        var make = new CapturedRecipe<>(List.of(input("S", 8), input("R", 1)), List.of(
                new CapturedRecipe.Amount<>("T", 1), new CapturedRecipe.Amount<>("S", 8)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", make)), true);
        var w = catalog.begin("T", 1, Map.of("R", 1L, "S", 8L), true, true, budget)
                .graphMode(GraphMode.FULL).catalysts(CatalystPolicy.MINIMAL);
        var target = w.proofTarget(WORK, MEMORY);
        try (w) {
            while (true) {
                boolean complete = w.step();
                var visible = w.latest().plan();
                if (early && visible != null && visible.status().executable() && w.coverage().complete()) {
                    if (complete) throw new AssertionError("Fixture never suspended after publication");
                    break;
                }
                if (complete) {
                    if (early) throw new AssertionError("No early snapshot");
                    break;
                }
            }
        }
        var snapshot = w.latest();
        if (snapshot.plan() == null || !snapshot.plan().status().executable() || snapshot.status().originalInfeasible())
            throw new AssertionError(snapshot);
        PlanVerifier.verify(snapshot.plan());
        if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased work memory");
        var proof = w.certificate(WORK, MEMORY);
        var replay = CapturedProof.verifyAgainst(proof, target, WORK, MEMORY);
        if (!replay.anchored() || replay.coverage() != VERIFIED || replay.execution() != VERIFIED)
            throw new AssertionError("Visible word disappeared " + replay);
    }

    public static void main(String[] args) {
        check(false);
        check(true);
    }
}
