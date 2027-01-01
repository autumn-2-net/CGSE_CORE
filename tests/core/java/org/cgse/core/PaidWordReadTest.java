// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** Receipt reads after physical validation must not repeat host-key lookups. */
public final class PaidWordReadTest {
    private static final class Item {
        final String id;
        boolean frozen;
        Item(String id) { this.id = id; }

        @Override public int hashCode() {
            if (frozen) throw new AssertionError("target hash after verification");
            return id.hashCode();
        }

        @Override public boolean equals(Object other) {
            if (frozen) throw new AssertionError("target comparison after verification");
            return other instanceof Item item && id.equals(item.id);
        }
    }

    public static void main(String[] args) {
        for (boolean shortfall : List.of(false, true))
            for (boolean force : List.of(false, true)) sample(shortfall, force);
    }

    private static void sample(boolean shortfall, boolean force) {
        var ore = new Item("ore");
        var plate = new Item("plate");
        var press = new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>(ore, 1)), Map.of(plate, 1L));
        var compiler = new GraphCompiler<>(List.of(press));
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false, () -> 1L);
        var owner = new GraphPlanningWork<>(compiler, plate, 1, shortfall ? Map.of() : Map.of(ore, 1L), false, force, budget);
        try {
            while (!owner.step()) {}
            var result = owner.result();
            if (shortfall) {
                if (!PlanRetention.preview(result) || !result.missing().equals(Map.of(ore, 1L)))
                    throw new AssertionError("lost bill " + result.status());
            } else if (!result.status().executable()) throw new AssertionError("lost paid plan " + result.status());
            var funded = result.fundedForVerification();
            PlanVerifier.verify(funded);
            var copy = result.withSeedOptimality(new GraphPlan.SeedOptimality(0, 0, true, true, shortfall));
            try (var check = PlanVerification.delivery(funded, budget, force)) {
                while (!check.step()) {}
                if (!check.verifiedDelta(ore).equals(BigInteger.ONE.negate())) throw new AssertionError("lost consumption");
                plate.frozen = true;
                if (!check.verifiedDelta(plate).equals(BigInteger.ONE) || !check.provesNetPrefix(result) ||
                        !PlanRetention.sameWitness(result, copy)) throw new AssertionError("lost paid target or word");
            } finally {
                plate.frozen = false;
            }
            if (shortfall && PlanRetention.sameWitness(result, funded)) throw new AssertionError("changed funding accepted");
        } finally {
            owner.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
    }
}
