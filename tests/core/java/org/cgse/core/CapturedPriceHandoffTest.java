// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static org.cgse.core.CapturedProof.Claim.*;

public final class CapturedPriceHandoffTest {
    private static final long WORK = 1_000_000, MEMORY = 16L << 20;
    private static final int A = 0, B = 1, T = 2;

    private static CapturedRecipe.Input<Integer> input(int id, long n) {
        return new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(id, n), null, false)));
    }

    public static void main(String[] args) {
        // P twice is a checked word. R consumes B and cannot produce it from nothing.
        // Necessarily pay at least two A and two B, with only one A in stock.
        var p = new CapturedRecipe<>(List.of(input(A, 1), input(B, 1)),
                List.of(new CapturedRecipe.Amount<>(T, 1)), false, false);
        var r = new CapturedRecipe<>(List.of(input(B, 2)), List.of(new CapturedRecipe.Amount<>(B, 1)), false, false);
        var entries = List.of(new CapturedCatalog.Entry<>("P", "P", p), new CapturedCatalog.Entry<>("R", "R", r));
        var coverage = new CapturedCatalog.Coverage(1, List.of(
                new CapturedCatalog.DomainCoverage("P", ONE, ONE, List.of(), true),
                new CapturedCatalog.DomainCoverage("R", ONE, ONE, List.of(), true)), true);
        var recipe = new GraphRecipe<>("P#0", "P", List.of(
                new GraphRecipe.Slot<>(A, 1, 0), new GraphRecipe.Slot<>(B, 1, 1)), Map.of(T, 1L));
        var plan = new GraphPlan<>(T, 2, false, new PlanStep.Batch("P#0", 2), Map.of("P#0", recipe),
                Map.of(A, 2, B, 2), Map.of(), Map.of(A, 1, B, 2), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var result = new CapturedCatalog.Result<>(plan, coverage);
        var order = new CapturedBounds.Order<>(T, 2, Map.of(A, 1L), Set.of(), Map.of(), false);
        var budget = new PlanningBudget(0, WORK, MEMORY, () -> false, System::nanoTime);
        var trusted = CapturedProof.capture(entries, true, T, 2, order.stock(), Set.of(), Map.of(),
                false, false, GraphMode.FULL, null, CapturedBounds.Facts.empty(), WORK, MEMORY);
        var target = new CapturedProof.Target(trusted.snapshot(), trusted.request(), GraphMode.FULL);
        try (var search = new CapturedCertification<>(entries, order, plan, budget)) {
            boolean done;
            Set<CapturedProof.Claim> previous = Set.of();
            do {
                done = search.step();
                var facts = search.paid();
                if (previous.equals(facts.claims())) continue;
                var proof = CapturedProof.capture(entries, true, T, 2, order.stock(), Set.of(), Map.of(),
                        false, false, GraphMode.FULL, result, facts, WORK, MEMORY);
                var replay = CapturedProof.verifyAgainst(proof, target, WORK, MEMORY);
                if (!replay.anchored() || replay.conditional() != CountProof.Verdict.VERIFIED ||
                        replay.evidence() != CountProof.Verdict.VERIFIED || !replay.checked().equals(facts.claims()) ||
                        !facts.claims().containsAll(previous))
                    throw new AssertionError("Previous " + previous + " paid " + facts + " replay " + replay);
                previous = facts.claims();
            } while (!done);
            if (!previous.containsAll(Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO)))
                throw new AssertionError("Incomplete separator " + previous);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased proof memory");
    }
}
