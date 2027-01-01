// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Preserve the FIRST acceptable word, even if an accidental rejection would
 * rotate to a second assembly whose own production proof cannot start. */
public final class CountFlowFirstTest {
    private static GraphRecipe<String> grow(String id, String ore, long out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("T", 1),
                new GraphRecipe.Slot<>(ore, 1)), Map.of("T", out));
    }

    private static long run(boolean walk, long cap, boolean affordable) {
        var list = List.of(grow("first", "A", 2), grow("second", "B", 3));
        var stock = Map.of("T", 2L, "A", 1L, "B", 1L);
        var counts = Map.of("first", BigInteger.ONE, "second", BigInteger.ONE);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("first", 1), new PlanStep.Batch("second", 1)));
        var budget = new PlanningBudget(0, cap, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        budget.enableMetrics();
        try (var flow = new CapturedFlowWitness<>(list, counts, "T", 5, stock,
                Set.of(), Map.of(), false, true, budget, GraphMode.FULL, walk ? word : null, false, false)) {
            try {
                while (!flow.step()) {
                    if (flow.result() != null) throw new AssertionError("premature publication");
                }
            } catch (PlanningBudget.Exhausted stopped) {
                if (affordable || stopped.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw stopped;
            }
            var paid = flow.result();
            if (!affordable) {
                if (paid != null || flow.orderRejected()) throw new AssertionError("unpaid replay decided the order");
            } else {
                if (paid == null || !paid.status().executable() || flow.orderRejected() || paid.netProductionVerified() ||
                        !paid.patternTimesExact().equals(counts) || walk && !paid.steps().equals(word) ||
                        !paid.initialExact().equals(Map.of("T", BigInteger.TWO, "A", BigInteger.ONE, "B", BigInteger.ONE)))
                    throw new AssertionError("first executable seed word not preserved");
                PlanVerifier.verify(paid);
                PlanVerifier.verifyRuntimeInventory(paid);
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
        var receipts = budget.candidates().origins().get(PlanningBudget.CandidateOrigin.ALLOCATION);
        if (receipts == null || receipts.proposed() != 1 || receipts.accepted() != (affordable ? 1 : 0)
                || receipts.rejected() != 0)
            throw new AssertionError("first order retried or dropped: " + receipts);
        return budget.searchWork();
    }

    public static void main(String[] args) {
        for (boolean walk : new boolean[]{true, false}) {
            long paid = run(walk, 1_000_000, true);
            run(walk, paid - 1, false);
            run(walk, paid, true);
            run(walk, paid + 1, true);
        }
    }
}
