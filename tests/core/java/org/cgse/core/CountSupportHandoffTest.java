// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Two indispensable productive routes, one initial target. Full owner, no private state. */
public final class CountSupportHandoffTest {
    private static GraphRecipe<String> make(String id, String input, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    private enum Cut { NONE, WORK, MEMORY, EXACT }

    public static void main(String[] args) {
        for (boolean direct : List.of(false, true)) for (boolean reverse : List.of(false, true))
            for (Cut cut : Cut.values()) run(direct, reverse, cut);
        System.out.println("CountSupportHandoffTest passed");
    }

    private static void run(boolean direct, boolean reverse, Cut cut) {
        var stock = Map.of("A", 1L, "B", 1L, "T", 1L);
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(make("plain", "A", "T"));
        recipes.add(new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("B", 1),
                new GraphRecipe.Slot<>("T", 1)), Map.of("T", 2L)));
        if (reverse) Collections.reverse(recipes);
        for (int i = 0; i < 8200; i++)
            recipes.add(make("decoy" + i, "absent" + i, direct ? "T" : "A"));
        var b = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var w = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "T", 3, stock, false, true, b)
                .catalysts(CatalystPolicy.MINIMAL).missingPreview(false);
        boolean offered = false;
        long held = 0;
        try {
            while (!w.step()) {
                var incumbent = w.latest().plan();
                if (offered || incumbent == null || !incumbent.status().executable()) continue;
                // A projection and a support search can finish in either
                // order. Inject pressure only on an admitted physical word.
                check(incumbent, stock);
                offered = true;
                switch (cut) {
                    case NONE -> {}
                    case MEMORY -> {
                        held = b.availableBytes();
                        if (held == 0) throw new AssertionError("No memory pressure to inject");
                        b.reserve(held);
                    }
                    case WORK -> b.charge(b.remainingWork() - 1);
                    case EXACT -> b.charge(b.remainingWork());
                }
            }
            if (!offered) throw new AssertionError("Missed the handoff before completion");
            check(w.result(), stock);
        } finally {
            w.close();
            if (held > 0) b.release(held);
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }

    private static void check(GraphPlan<String> plan, Map<String, Long> stock) {
        // Each recipe gains exactly one T. Initial T=1, hence both
        // productive routes must run once, with no borrowed material.
        if (!plan.status().executable() || !plan.patternTimes().equals(Map.of("grow", 1L, "plain", 1L)) ||
                !plan.initial().equals(stock) || !plan.missingExact().isEmpty())
            throw new AssertionError("Lost funded support " + plan.status() + " " + plan.patternTimes());
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
    }
}
