// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Two indispensable productive routes, one initial target. Full owner, no private state. */
public final class CountSupportHandoffTest {
    private static GraphRecipe<String> make(String id, String input, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"control", "work", "pressure", "directlimit",
                "controlnext", "worknext", "pressurenext", "directlimitnext"} : args) run(mode);
    }

    private static void run(String mode) {
        boolean next = mode.contains("next");
        var stock = Map.of("A", 1L, "B", 1L, "T", 1L);
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(make("plain", "A", "T"));
        recipes.add(new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("B", 1),
                new GraphRecipe.Slot<>("T", 1)), Map.of("T", 2L)));
        if (mode.contains("reverse")) Collections.reverse(recipes);
        for (int i = 0; i < 8200; i++)
            recipes.add(make("decoy" + i, "absent" + i, mode.endsWith("direct") ? "T" : "A"));
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        b.enableMetrics();
        var w = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "T", 3, stock, false, true, b)
                .catalysts(CatalystPolicy.MINIMAL).missingPreview(false);
        boolean offered = false, released = false;
        long held = 0;
        try {
            while (!w.step()) {
                if (!offered && b.candidates().origins().containsKey(PlanningBudget.CandidateOrigin.SUPPORT_NEIGHBORHOOD)) {
                    offered = true;
                    System.out.println("paid support " + mode + " search=" + b.searchWork() + " compile=" + b.compilationWork());
                    // A different branch can consume the shared account between the two validations.
                    if (mode.startsWith("pressure")) {
                        held = b.availableBytes();
                        b.reserve(held);
                    } else if (mode.startsWith("work")) {
                        b.charge(b.remainingWork() - 10_000);
                    } else if (mode.startsWith("directlimit")) {
                        b.charge(b.remainingWork());
                    }
                }
                if (held > 0 && b.diagnostics().contains("released_for_final_validation")) {
                    released = true;
                    b.release(held);
                    held = 0;
                    b.charge(b.remainingWork());
                }
            }
            var p = w.result();
            System.out.println("offered=" + offered + " released=" + released + " result=" + p.result() +
                    " remaining=" + b.remainingWork() + " " + b.candidates());
            var observed = b.candidates().origins().get(PlanningBudget.CandidateOrigin.SUPPORT_NEIGHBORHOOD);
            boolean paidInPlace = held > 0 && observed != null && observed.accepted() == 1 && observed.inconclusive() == 0;
            if (!offered || mode.startsWith("pressure") && !(released || paidInPlace)) throw new AssertionError("fixture missed support handoff " + b.diagnostics());
            if (!p.feasible()) throw new AssertionError("lost verified support " + b.diagnostics());
            // Each recipe gains exactly one T. Initial T=1, hence both are required.
            // Gross is 1+2=3 and neither a decoy nor a smaller submultiset suffices.
            if (!p.patternTimes().equals(Map.of("grow", 1L, "plain", 1L)) || !p.initial().equals(stock))
                throw new AssertionError("unexpected plan " + p.patternTimes() + " " + p.initial());
            PlanVerifier.verify(p);
            PlanVerifier.verifyRuntimeInventory(p);
        } finally {
            w.close();
            if (held > 0) b.release(held);
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
