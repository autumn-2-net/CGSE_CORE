// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

/** A submitted physical word can outlive the catalog revision which priced it. */
public final class PublicationScopeTest {
    public static void main(String[] args) {
        var recipe = new GraphRecipe<>("cast", "provider", List.of(new GraphRecipe.Slot<>("ore", 3)), Map.of("bar", 1L));
        var word = new PlanStep.Batch("cast", Long.MAX_VALUE);
        var amount = BigInteger.valueOf(Long.MAX_VALUE).multiply(BigInteger.valueOf(3));
        var full = new GraphPlan<>("bar", Long.MAX_VALUE, false, word, Map.of("cast", recipe),
                Map.of("ore", amount), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 17, 43);
        PlanVerifier.verify(full);
        var priced = full.withSeedOptimality(new GraphPlan.SeedOptimality(0, 0, true, true, false))
                .withAlternatives(List.of(full));
        var counts = priced.patternTimesExact();
        var witness = priced.witnessOnly();
        if (witness.result() != GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL || witness.seedOptimality() != null ||
                !witness.alternatives().isEmpty() || !witness.patternTimesExact().equals(counts) ||
                witness.steps() != word || !witness.initialExact().equals(full.initialExact()) ||
                priced.seedOptimality() == null || priced.alternatives().isEmpty())
            throw new AssertionError("a scoped copy lost the word or changed its source");
        PlanVerifier.verify(witness);
        var missing = Map.of("ore", amount.subtract(BigInteger.TEN));
        for (var status : GraphPlan.Result.values()) {
            if (status == GraphPlan.Result.FEASIBLE || status == GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL) continue;
            boolean bill = status == GraphPlan.Result.MISSING_INPUT || status == GraphPlan.Result.MISSING_SEED ||
                    status == GraphPlan.Result.INCOMPLETE_MODEL;
            var alternative = new GraphPlan<>("bar", Long.MAX_VALUE, false, word, full.recipes(),
                    full.initialExact(), Map.of(), bill ? missing : Map.of(), status, 17, 43);
            if (bill) {
                var original = alternative.withRefillOptimality(new GraphPlan.RefillOptimality(true, true))
                        .withMissingSources(GraphPlan.MissingSource.CYCLE_BOUNDARY, Map.of());
                var historical = original.witnessOnly();
                if (historical.feasible() || !historical.conditionalPreview() ||
                        !historical.missingExact().equals(missing) || historical.refillOptimality() != null ||
                        !historical.missingBoundary("ore").equals(original.missingBoundary("ore")) ||
                        original.refillOptimality() == null || !original.initialExact().equals(historical.initialExact()))
                    throw new AssertionError("changed historical bill " + status);
                PlanVerifier.verify(historical.fundedForVerification());
            } else {
                try {
                    alternative.witnessOnly();
                    throw new AssertionError("promoted negative or undecided status " + status);
                } catch (IllegalStateException expected) {
                    // A receipt without a physical witness cannot change scope.
                }
            }
        }
    }
}
