// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

public final class PlanChannelSeedJoinTest {
    public static void main(String[] args) {
        var recipe = new GraphRecipe<>("P", "P", List.of(new GraphRecipe.Slot<>(0, 1), new GraphRecipe.Slot<>(1, 1)),
                Map.of(0, 1L, 1, 1L, 2, 1L));
        var seeds = Map.of(0, 1L, 1, 1L);
        var plan = new GraphPlan<>(2, 1, true, new PlanStep.Batch("P", 1), Map.of("P", recipe),
                seeds, seeds, Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
        var types = plan.withSeedOptimality(new GraphPlan.SeedOptimality(2, 2, true, false, false));
        var quantities = plan.withSeedOptimality(new GraphPlan.SeedOptimality(1, 2, false, true, false));
        if (!PlanRetention.sameWitness(types, quantities)) throw new AssertionError("Fixture identity changed");
        for (boolean first : List.of(true, false)) {
            var owner = new PlanChannel<Integer>(1);
            owner.select(first ? types : quantities);
            var paid = owner.settle(first ? quantities : types).seedOptimality();
            if (paid == null || !paid.cardinalityProven() || !paid.quantitiesParetoProven() || paid.lowerTypeBound() != 2)
                throw new AssertionError("Lost same-model seed evidence " + paid);
        }
        var owner = new PlanChannel<Integer>(1);
        owner.select(types);
        var child = new PlanChannel<Integer>(1);
        child.forward(owner, PlanChannel.Scope.SUBSET);
        child.select(quantities);
        if (owner.latest().plan() != types) throw new AssertionError("Subset certificate escaped");
        var peer = new PlanChannel<Integer>(1);
        peer.forward(owner, PlanChannel.Scope.EXACT);
        peer.select(quantities.withSeedOptimality(new GraphPlan.SeedOptimality(1, 2, false, true, true)));
        if (owner.latest().plan() != types) throw new AssertionError("Funding scope changed");
        peer.select(quantities);
        var merged = owner.latest().plan().seedOptimality();
        if (!merged.cardinalityProven() || !merged.quantitiesParetoProven()) throw new AssertionError(merged);

        // The physical preview holds the same startup keys. Joining two
        // partial certificates must not undo itself at the last sweep step.
        var bill = GraphPlan.ownedRefill(plan, plan.steps(), plan.recipes(), plan.initialExact(),
                plan.initialExact(), GraphPlan.Result.MISSING_INPUT, 0);
        PlanVerifier.verify(bill.fundedForVerification());
        var support = bill.withSeedOptimality(new GraphPlan.SeedOptimality(2, 2, true, false, true))
                .withRefillOptimality(new GraphPlan.RefillOptimality(true, false));
        var units = bill.withSeedOptimality(new GraphPlan.SeedOptimality(1, 2, false, true, true))
                .withRefillOptimality(new GraphPlan.RefillOptimality(false, true));
        var alternate = new GraphRecipe<>("Q", "Q", List.of(new GraphRecipe.Slot<>(3, 1), new GraphRecipe.Slot<>(4, 1)),
                Map.of(3, 1L, 4, 1L, 2, 1L));
        var reserve = Map.of(3, 1L, 4, 1L);
        var other = new GraphPlan<>(2, 1, true, new PlanStep.Batch("Q", 1), Map.of("Q", alternate),
                reserve, reserve, reserve, GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(other.fundedForVerification());
        for (boolean first : List.of(true, false)) {
            var budget = new PlanningBudget(0, 1000, 1L << 20, () -> false, () -> 0L);
            try (var sweep = RefillPublication.merge(support, units, first ? support : units, budget)) {
                boolean complete = false;
                do {
                    var checked = sweep.result();
                    if (!checked.alternatives().isEmpty() || !checked.seedOptimality().cardinalityProven() ||
                            !checked.seedOptimality().quantitiesParetoProven() ||
                            !checked.refillOptimality().equals(new GraphPlan.RefillOptimality(true, true)))
                        throw new AssertionError("Split proof after publication " + checked.seedOptimality());
                    if (complete) break;
                    complete = sweep.step();
                } while (true);
            }
            // The same rule applies to a non-primary member. Quantity
            // evidence on its own must survive even without a refill bound.
            var a = bill.withSeedOptimality(support.seedOptimality());
            var b = bill.withSeedOptimality(units.seedOptimality());
            var trade = RefillFrontier.trade(other.withAlternatives(List.of(first ? a : b)), first ? b : a, budget);
            while (!trade.step()) budget.checkCancellation();
            var choices = trade.result().alternatives();
            if (!PlanRetention.sameWitness(other, trade.result()) || choices.size() != 1 ||
                    !choices.get(0).seedOptimality().cardinalityProven() ||
                    !choices.get(0).seedOptimality().quantitiesParetoProven())
                throw new AssertionError("Split non-primary seed evidence");
            if (budget.reservedBytes() != 0) throw new AssertionError("Proof merge leak");
        }
    }
}
