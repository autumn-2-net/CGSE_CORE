// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A failed resumable verifier may be retired or start again, but cannot advance
 * past an invalid prefix, delivery or retained seed. Uses the public entry only. */
public final class RejectedReplayTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "valid validold prefix prefixold delivery deliveryold seed seedold".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        boolean finalSeed = mode.startsWith("seed"), delivery = mode.startsWith("delivery");
        boolean valid = mode.startsWith("valid");
        var press = new GraphRecipe<>("press","press",List.of(new GraphRecipe.Slot<>("ore",1)),Map.of("plate",1L));
        PlanStep word = delivery ? new PlanStep.Sequence(List.of()) : new PlanStep.Batch("press",1);
        var plan = new GraphPlan<>("plate", 1, finalSeed, word, delivery ? Map.of() : Map.of("press",press),
                valid || finalSeed ? Map.of("ore",1L) : Map.of(), finalSeed ? Map.of("tool",1L) : Map.of(),
                Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        boolean rejected = false;
        try { PlanVerifier.verify(plan); }
        catch (IllegalArgumentException expected) { rejected = true; }
        if (rejected == valid) throw new AssertionError("bad independent oracle");
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false, () -> 1L, !mode.endsWith("old"));
        try (var verification = new PlanVerification<>(plan,b)) {
            for (int call = 1; call <= 2; ++call) {
                try {
                    while (!verification.step()) {}
                    if (!valid) throw new AssertionError("invalid replay admitted on call " + call);
                } catch (IllegalArgumentException | IllegalStateException expected) {
                    if (valid || call == 1 && !(expected instanceof IllegalArgumentException)) throw expected;
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
    }
}
