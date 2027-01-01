// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Each visible prefix must be safe even if no subsequent operation can run. */
public final class GraphDeliveryReviewTest {
    private static final Map<String, Long> RESERVE = Map.of("keep", 1L);

    private static GraphPlan<String> make(String raw, boolean reserve, boolean funded) {
        var recipe = new GraphRecipe<>(raw, raw, List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of("T", 1L));
        var bill = funded ? Map.of(raw, 1L, "keep", 1L) : RESERVE;
        return new GraphPlan<>(new String("T"), 1, true, new PlanStep.Batch(raw, 1),
                Map.of(raw, recipe), bill, reserve ? RESERVE : Map.of(), bill, PlanningStatus.refill(false), 0, 0);
    }

    private static GraphPlan<String> borrowed() {
        var bill = Map.of("keep", 1L, "T", 1L);
        return new GraphPlan<>("T", 1, true, new PlanStep.Sequence(List.of()), Map.of(), bill, RESERVE, bill,
                PlanningStatus.refill(false), 0, 0);
    }

    private static GraphPlan<String> review(GraphPlan<String> plan, long limit, boolean alreadyChecked) {
        var recipes = new ArrayList<>(plan.recipes().values());
        for (var sibling : plan.alternatives()) recipes.addAll(sibling.recipes().values());
        return review(plan, limit, alreadyChecked, new GraphCompiler<>(recipes), Map.of());
    }

    private static GraphPlan<String> review(GraphPlan<String> plan, long limit, boolean alreadyChecked,
                                            GraphCompiler<String> catalog, Map<String, Long> stock) {
        var budget = new PlanningBudget(0, limit, 16L << 20, () -> false, () -> 0);
        var check = new RefillWitnessCheck<>(catalog, stock, Set.of(), RESERVE, Set.of(), true, budget,
                funded -> PlanVerification.delivery(funded, budget, true));
        try (var cursor = new GraphDeliveryReview<>(plan, alreadyChecked, "T", 1, true, budget, check)) {
            try {
                while (cursor.advance() != TaskState.FINISHED) budget.checkCancellation();
            } catch (PlanningBudget.Exhausted stopped) {
                if (stopped.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw stopped;
            }
            return cursor.prefix();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leaked review memory");
        }
    }

    private static void deliveryUpgrade() {
        var supply = make("raw", true, true);
        var preview = GraphPlan.ownedRefill(supply, supply.steps(), supply.recipes(), supply.initialExact(),
                Map.of("raw", BigInteger.ONE), PlanningStatus.unresolved(PlanningStatus.Model.INCOMPLETE), 0);
        var first = make("first", true, true).fundedForVerification();
        var second = make("second", true, true).fundedForVerification();
        var unknown = make("unknown", true, true).fundedForVerification();
        var alias = make("first", true, true).fundedForVerification();
        var negative = GraphPlan.ownedRefill(first, first.steps(), first.recipes(),
                Map.of("keep", BigInteger.ONE, "first", BigInteger.ONE, "X", BigInteger.ONE.negate()),
                Map.of(), PlanningStatus.funded(), 0);
        var missingBinding = GraphPlan.ownedRefill(first, first.steps(), Map.of(), first.initialExact(),
                Map.of(), PlanningStatus.funded(), 0);
        var plan = preview.withAlternatives(List.of(unknown, alias, negative, missingBinding,
                preview.fundedForVerification(), preview.reportedInDomain(PlanningStatus.funded(), 0, 0), first, second));
        var compiler = new GraphCompiler<>(List.of(supply.recipes().get("raw"), first.recipes().get("first"),
                second.recipes().get("second")));
        var stock = Map.of("keep", 1L, "first", 1L, "second", 1L, "unknown", 1L);
        boolean delivered = false, complete = false;
        for (int limit = 1; limit <= 256; limit++) {
            var accepted = review(plan, limit, true, compiler, stock);
            if (accepted == null || delivered && !accepted.status().executable()) throw new AssertionError("Lost paid prefix");
            if (!accepted.status().executable()) {
                if (!accepted.alternatives().isEmpty()) throw new AssertionError("Invalid or hidden delivery");
                continue;
            }
            delivered = true;
            if (!PlanRetention.sameWitness(first, accepted) || accepted.alternatives().size() > 1)
                throw new AssertionError("Wrong stock, binding or primary");
            PlanVerifier.verifyRuntimeInventory(accepted);
            if (!accepted.alternatives().isEmpty()) {
                if (!PlanRetention.sameWitness(second, accepted.alternatives().get(0)))
                    throw new AssertionError("Wrong alternate delivery");
                complete = true;
            } else if (complete) throw new AssertionError("Lost alternate delivery");
        }
        if (!complete) throw new AssertionError("Never reached the funded siblings");
    }

    public static void main(String[] args) {
        deliveryUpgrade();
        var primary = make("A", true, true);
        var invalidLeader = borrowed().withAlternatives(List.of(make("Z", false, true), primary, make("B", true, true)));
        var recovered = review(invalidLeader, 1000, false);
        if (recovered == null || !recovered.recipes().containsKey("A") || recovered.alternatives().size() != 1 ||
                !recovered.alternatives().get(0).recipes().containsKey("B"))
            throw new AssertionError("Rejecting one word lost its verified siblings");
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
