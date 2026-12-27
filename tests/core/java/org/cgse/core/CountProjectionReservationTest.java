// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Cancelling a request for scratch rows must never spend the parent model's lease. */
public final class CountProjectionReservationTest {
    public static void main(String[] args) {
        var rule = new GraphRecipe<>("make", "binding", List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L));
        for (int cut = 1; ; cut++) {
            int[] remaining = {0};
            var budget = new PlanningBudget(0, 200_000, () -> remaining[0] > 0 && --remaining[0] == 0);
            boolean cancelled = false;
            try (var owner = RecipeCountModel.forProofs(new GraphCompiler<>(List.of(rule)), "T", 1, Map.of("R", 1L),
                    Map.of(), Set.of(), Set.of(), true, budget)) {
                long held = budget.reservedBytes();
                try (var projection = new CountRefinedProjection<>(Objects.requireNonNull(owner), budget, 50_000, 128, false)) {
                    remaining[0] = cut;
                    try {
                        projection.step();
                    } catch (CancellationException expected) {
                        cancelled = true;
                    }
                    if ((remaining[0] == 0) != cancelled) throw new AssertionError("Cancellation swallowed");
                }
                if (budget.reservedBytes() != held) throw new AssertionError("Unbalanced row reservation at cut " + cut);
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Parent model leaked");
            if (!cancelled) break;
        }
        System.out.println("CountProjectionReservationTest PASS");
    }
}
