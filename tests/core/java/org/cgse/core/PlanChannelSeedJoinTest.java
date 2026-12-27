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
    }
}
