// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Manufactured quantity can include stock needed to start the productive step. */
public final class GrossPreviewTest {
    private static void run(long consumed, long produced, long amount, boolean supplied,
                            boolean preview, boolean expected) {
        var rule = new GraphRecipe<>("grow", "grow",
                List.of(new GraphRecipe.Slot<>("T", consumed), new GraphRecipe.Slot<>("R", 1)),
                Map.of("T", produced));
        var stock = Map.of("T", Math.max(amount, consumed), "R", supplied ? 1L : 0L);
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        try (var trial = new AllocationSearch.Candidate<>(new PlanStep.Batch("grow", 1),
                Map.of("grow", rule), "T", amount, stock, Map.of(), Set.of(), false, true, preview,
                b, System.nanoTime())) {
            while (!trial.step()) {
                if (trial.plan != null) throw new AssertionError("premature production claim");
            }
            var plan = trial.plan;
            if ((plan != null) != expected) throw new AssertionError("incorrect production verdict");
            if (expected) {
                if (plan.status().executable() != supplied ||
                        !plan.missing().equals(supplied ? Map.of() : Map.of("R", 1L)) ||
                        !plan.initial().equals(Map.of("T", consumed, "R", 1L)))
                    throw new AssertionError("incorrect original inventory");
                PlanVerifier.verifyRuntimeInventory(supplied ? plan : plan.fundedForVerification());
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("workspace leak");
    }

    public static void main(String[] args) {
        for (boolean supplied : List.of(true, false)) {
            run(1, 2, 2, supplied, true, true); // one unit gained, two physically produced
            run(1, 1, 1, supplied, true, false); // merely returned
            run(1, 2, 3, supplied, true, false); // original stock is not production
            run(1, 3, 2, supplied, true, true); // direct net gain
            run(1, 2, 2, supplied, false, supplied);
        }
    }
}
