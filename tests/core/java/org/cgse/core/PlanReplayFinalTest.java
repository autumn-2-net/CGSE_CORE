// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Current catalog, prefix, goals and net physical production are already checked.
 * No restart scan is requested. A forced one-way recipe needs no further search. */
public final class PlanReplayFinalTest {
    private static final long WIDE = 1_000_000;
    private static String trigger = "";
    private static boolean touched;
    private record Item(String name) {
        @Override public int hashCode() {
            if (!trigger.isEmpty() && !touched && name.equals("plate")) {
                for (var f : Thread.currentThread().getStackTrace()) {
                    if (!f.getClassName().equals(GraphPlan.class.getName()) || !f.getMethodName().equals("replayed")) continue;
                    touched = true;
                    switch (trigger) {
                        case "hash" -> throw new IllegalStateException("copying optional net production bit");
                        case "cancel" -> throw new CancellationException("cancel at replay");
                        case "fatal" -> throw new AssertionError("fatal at replay");
                    }
                }
            }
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

    private static long replay(boolean next, boolean force, long work, boolean complete) {
        var b = new PlanningBudget(0, work, WIDE, 0, 16L << 20, () -> false, () -> 1L, next);
        var c = new GraphCompiler<>(List.of(PRESS));
        // NEXT stores exact multiplicities on the proposal. Never let calibration warm the subject.
        var word = word();
        var owner = new GraphPlanningWork<>(c, PLATE, 1, Map.of(ORE, 1L), false, force, b).reuseCandidate(word);
        try {
            GraphPlan<Item> result;
            try {
                while (!owner.step()) {}
                result = owner.result();
            } catch (PlanningBudget.Exhausted stop) {
                result = owner.limited(stop);
            }
            System.out.println("force=" + force + " work=" + b.searchWork() + "/" + work +
                    " receipt=" + result.result() + " copy_lookup=" + touched + " " + b.diagnostics());
            if (complete) {
                if (result == word || !result.feasible() || result.steps() != word.steps() ||
                        !result.initialExact().equals(word.initialExact()) || !result.missingExact().isEmpty())
                    throw new AssertionError("lost current paid replay: " + result.result());
            } else if (result.result() != GraphPlan.Result.SEARCH_LIMIT)
                throw new AssertionError("unpaid verification promoted to " + result.result());
            return b.searchWork();
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    private static void mustReject(boolean next, boolean startup) {
        var grow = new GraphRecipe<>("grow", "grow",
                List.of(new GraphRecipe.Slot<>(ORE, 1), new GraphRecipe.Slot<>(new Item("fuel"), 1)), Map.of(ORE, 2L));
        var loop = new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>(PLATE, 1)), Map.of(PLATE, 1L));
        var recipe = startup ? PRESS : loop;
        var c = new GraphCompiler<>(startup ? List.of(PRESS, grow) : List.of(loop));
        var stock = Map.of(startup ? ORE : PLATE, 1L);
        var proposal = new GraphPlan<>(PLATE, 1, startup, new PlanStep.Batch(recipe.id(), 1),
                Map.of(recipe.id(), recipe), stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(proposal);
        var b = new PlanningBudget(0, WIDE, WIDE, 0, 16L << 20, () -> false, () -> 1L, next);
        var owner = new GraphPlanningWork<>(c, PLATE, 1, stock, startup, true, b).reuseCandidate(proposal);
        try {
            while (!owner.step() && !b.diagnostics().contains("declined; reason=")) {}
            String reason = startup ? "seed_startup" : "force_craft_NON_PRODUCTIVE";
            if (!b.diagnostics().contains("declined; reason=" + reason) || b.diagnostics().contains("accepted; recipes="))
                throw new AssertionError("accepted invalid replay or wrong reason: " + reason);
        } finally {
            owner.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control work workold short shortold hash cancel fatal zero zeroold preserve preserveold".split(" ") : args)
            sample(mode);
    }

    private static void sample(String mode) {
        trigger = "";
        touched = false;
        boolean next = !mode.endsWith("old");
        if (mode.startsWith("preserve") || mode.startsWith("zero")) {
            mustReject(next, mode.startsWith("preserve"));
            return;
        }
        long paid = replay(next, false, WIDE, true);
        if (Set.of("hash", "cancel", "fatal").contains(mode)) trigger = mode;
        boolean shortByOne = mode.startsWith("short");
        long grant = shortByOne ? paid-1 : mode.startsWith("work") ? paid : WIDE;
        try {
            replay(next, true, grant, !shortByOne);
        } catch (CancellationException stop) {
            if ("cancel".equals(mode) && touched) return;
            throw stop;
        } catch (AssertionError error) {
            if ("fatal".equals(mode) && touched && "fatal at replay".equals(error.getMessage())) return;
            throw error;
        }
        // Avoid requiring the redundant hash lookup in implementations that eliminate it.
        if (touched && ("cancel".equals(mode) || "fatal".equals(mode))) throw new AssertionError("suppressed stop");
    }
}
