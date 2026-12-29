// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Current catalog, prefix, goals and net physical production are already checked.
 * No restart scan is requested. A forced one-way recipe needs no further search. */
public final class PlanReplayFinalTest {
    private static final long WIDE = 1_000_000;
    private static boolean sealed;
    private record Item(String name) {
        @Override public int hashCode() {
            if (sealed) throw new AssertionError("replay consulted keys after final validation");
            return name.hashCode();
        }
    }
    private static final Item ORE = new Item("ore"), PLATE = new Item("plate");
    private static final GraphRecipe<Item> PRESS = new GraphRecipe<>("press", "press",
            List.of(new GraphRecipe.Slot<>(ORE, 1)), Map.of(PLATE, 1L));
    private static GraphPlan<Item> word() {
        return new GraphPlan<>(PLATE, 1, false, new PlanStep.Batch("press", 1),
            Map.of("press", PRESS), Map.of(ORE, 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static void copy() {
        var b = new PlanningBudget(0, WIDE, 16L << 20, () -> false, System::nanoTime);
        var original = word();
        var other = word();
        try (var verified = PlanVerification.delivery(original, b, true)) {
            while (!verified.step()) {}
            long paid = b.threadTicks();
            GraphPlan<Item> replayed;
            try {
                sealed = true;
                try {
                    other.replayed(verified, paid, 0);
                    throw new AssertionError("foreign witness accepted");
                } catch (IllegalStateException expected) {
                    // A structural twin has no right to the original's check.
                }
                replayed = original.replayed(verified, paid, 0);
            } finally {
                sealed = false;
            }
            if (b.threadTicks() != paid || replayed == original || replayed.steps() != original.steps() ||
                    !replayed.netProductionVerified() || !replayed.initialExact().equals(original.initialExact()))
                throw new AssertionError("lost verified net production");
            PlanVerifier.verifyRuntimeInventory(replayed);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked replay");
    }

    private static void mustReject(boolean startup) {
        var grow = new GraphRecipe<>("grow", "grow",
                List.of(new GraphRecipe.Slot<>(ORE, 1), new GraphRecipe.Slot<>(new Item("fuel"), 1)), Map.of(ORE, 2L));
        var loop = new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>(PLATE, 1)), Map.of(PLATE, 1L));
        var recipe = startup ? PRESS : loop;
        var c = new GraphCompiler<>(startup ? List.of(PRESS, grow) : List.of(loop));
        var stock = Map.of(startup ? ORE : PLATE, 1L);
        var proposal = new GraphPlan<>(PLATE, 1, startup, new PlanStep.Batch(recipe.id(), 1),
                Map.of(recipe.id(), recipe), stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(proposal);
        var b = new PlanningBudget(0, WIDE, WIDE, 0, 16L << 20, () -> false, () -> 1L);
        try (var replay = new PlanReuseVerification<>(proposal, c, PLATE, 1, stock, Set.of(), Map.of(),
                startup, true, b, 0)) {
            while (!replay.step()) {}
            if (replay.result() != null)
                throw new AssertionError(startup ? "ignored startup loss" : "credited a zero-gain return");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked failed proposal");
    }

    public static void main(String[] args) {
        copy();
        mustReject(false);
        mustReject(true);
    }
}
