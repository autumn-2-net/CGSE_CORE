// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A rejected candidate and a partially consumed cursor never authorize a second subject. */
public final class WitnessScopeResumeTest {
    private static final GraphRecipe<String> R = new GraphRecipe<>("p", "p",
            List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("G", 1L));
    private static final PlanStep STEP = new PlanStep.Batch("p", 1);

    private static GraphPlan<String> bill(boolean gap) {
        return new GraphPlan<>("G", 1, false, STEP, Map.of("p", R), R.inputs(), Map.of(),
                gap ? R.inputs() : Map.of(), gap ? GraphPlan.Result.MISSING_INPUT :
                        GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
    }

    private static void run(String mode) {
        var b = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        var v = new RefillWitnessCheck<>(new GraphCompiler<>(List.of(R)), Map.of(), Set.of(),
                mode.equals("seed") ? Map.of("X", 1L) : Map.of(),
                mode.equals("excluded") ? Set.of("p") : Set.of(), true, b);
        var paid = bill(true);
        var forged = bill(false);
        try {
            boolean switched = mode.equals("switch") || mode.equals("policy");
            var first = mode.equals("gap") ? forged : paid;
            boolean done = v.step(first);
            if (switched) {
                if (done) throw new AssertionError("did not suspend");
            } else {
                while (!done) done = v.step(first);
                if (v.accepted() != mode.equals("valid")) throw new AssertionError("wrong initial decision");
            }
            try {
                var second = mode.equals("switch") ? forged : first;
                while (!v.step(second, mode.equals("policy"))) {}
                if (switched || v.accepted() != mode.equals("valid"))
                    throw new AssertionError("re-entering " + mode + " reused an unrelated check");
            } catch (IllegalStateException stale) {
                if (!switched || v.accepted()) throw stale;
            }
            v.reset();
            while (!v.step(paid)) {}
            if (v.accepted() == (mode.equals("excluded") || mode.equals("seed")))
                throw new AssertionError("reset retained previous result");
        } finally {
            v.reset();
            if (b.reservedBytes() != 0) throw new AssertionError("leaked witness state");
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "valid excluded seed gap switch policy".split(" ") : args)
            run(mode);
    }
}
