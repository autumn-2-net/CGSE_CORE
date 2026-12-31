// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

/** Each visible prefix must be safe even if no subsequent operation can run. */
public final class GraphDeliveryReviewTest {
    private static final Map<String, Long> RESERVE = Map.of("keep", 1L);

    private static GraphPlan<String> make(String raw, boolean reserve, boolean funded) {
        var recipe = new GraphRecipe<>(raw, raw, List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of("T", 1L));
        var bill = funded ? Map.of(raw, 1L, "keep", 1L) : RESERVE;
        return new GraphPlan<>(new String("T"), 1, true, new PlanStep.Batch(raw, 1),
                Map.of(raw, recipe), bill, reserve ? RESERVE : Map.of(), bill, GraphPlan.Result.MISSING_INPUT, 0, 0);
    }

    private static GraphPlan<String> borrowed() {
        var bill = Map.of("keep", 1L, "T", 1L);
        return new GraphPlan<>("T", 1, true, new PlanStep.Sequence(List.of()), Map.of(), bill, RESERVE, bill,
                GraphPlan.Result.MISSING_INPUT, 0, 0);
    }

    private static GraphPlan<String> review(GraphPlan<String> plan, long limit, boolean alreadyChecked) {
        var budget = new PlanningBudget(0, limit, 16L << 20, () -> false, () -> 0);
        try (var cursor = new GraphDeliveryReview<>(plan, alreadyChecked, "T", 1, true, RESERVE, budget,
                funded -> PlanVerification.delivery(funded, budget, true))) {
            try {
                while (cursor.advance() != TaskState.FINISHED) budget.checkCancellation();
            } catch (PlanningBudget.Exhausted stopped) {
                if (stopped.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stopped;
            }
            return cursor.prefix();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leaked review memory");
        }
    }

    public static void main(String[] args) {
        var primary = make("A", true, true);
        var plan = primary.withAlternatives(List.of(
                make("B", true, true), borrowed(), make("C", false, true), make("D", true, false), make("E", true, true)));
        if (review(borrowed(), 1000, false) != null || review(make("Z", false, true), 1000, false) != null)
            throw new AssertionError("rewarded target stock or dropped seed");
        for (boolean paid : new boolean[]{false, true}) {
            int last = -1;
            for (int limit = 1; limit <= 128; limit++) {
                var current = review(plan, limit, paid);
                if (current == null) {
                    if (paid || last >= 0) throw new AssertionError("lost accepted primary");
                    continue;
                }
                PlanVerifier.verify(current.fundedForVerification());
                if (!current.recipes().containsKey("A") || current.alternatives().size() < last)
                    throw new AssertionError("lost approved prefix");
                last = current.alternatives().size();
                int index = 0;
                for (var option : current.alternatives()) {
                    PlanVerifier.verify(option.fundedForVerification());
                    if (!option.recipes().containsKey(List.of("B", "E").get(index++)))
                        throw new AssertionError("wrong production, opening or reserve");
                }
            }
            if (last != 2) throw new AssertionError("omitted approved option");
        }
    }
}
