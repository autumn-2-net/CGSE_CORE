// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

/** The original force contract was discharged by a productive target seed.
 * Observe the real branch, never replace its answer or its verifier. */
public final class CountForceReplayTest {
    private static final class Clock implements LongSupplier {
        IntegerCountSearch<String> owner;
        int visits, published, cut;
        public long getAsLong() {
            if (owner == null) return 1L;
            visits++;
            if (published == 0 && owner.result() != null) published = visits;
            return cut > 0 && visits >= cut ? 1_000_001L : 1L;
        }
    }

    private static void check(GraphPlan<String> plan) {
        if (plan == null || !plan.status().executable() || plan.amount() != 2 || !plan.target().equals("T") ||
                plan.netProductionVerified() || !plan.missingExact().isEmpty() ||
                !plan.patternTimesExact().equals(Map.of("grow", BigInteger.ONE)) ||
                !plan.initialExact().equals(Map.of("T", BigInteger.ONE, "ore", BigInteger.ONE)))
            throw new AssertionError("expected one productive firing, net=1, gross=2");
        PlanVerifier.verify(plan);
        var budget = new PlanningBudget(0, 1_000_000, () -> false);
        try (var verification = new PlanVerification<>(plan, budget)) {
            while (!verification.step()) {}
            try (var proof = new ForceCraftProof<>(plan, verification, Map.of(), budget)) {
                while (!proof.step()) {}
                if (!proof.proved()) throw new AssertionError("force obligation");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("oracle memory");
    }

    private static int run(boolean lift, int cut, boolean expectWitness) {
        var clock = new Clock();
        clock.cut = cut;
        var budget = new PlanningBudget(1, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, clock);
        var grow = new GraphRecipe<>("grow", "grow",
                List.of(new GraphRecipe.Slot<>("T", 1), new GraphRecipe.Slot<>("ore", 1)), Map.of("T", 2L));
        var compiler = new GraphCompiler<>(List.of(grow));
        var stock = Map.of("T", 1L, "ore", 1L);
        try (var search = new IntegerCountSearch<>(compiler, "T", 2, stock, Map.of(),
                Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            clock.owner = search;
            try {
                if (lift) {
                    try (var proposed = search.proposal(new BigInteger[]{BigInteger.ONE}, new PlanStep.Batch("grow", 1))) {
                        BranchTurns.drive(proposed);
                        search.collectSettled(List.of(proposed));
                    }
                } else while (!search.step()) {}
                budget.checkpoint();
            } catch (PlanningBudget.Exhausted stopped) {
                if (cut == 0 || stopped.limit() != PlanningStatus.Stop.TIMEOUT) throw stopped;
            }
            if (search.infeasible()) throw new AssertionError("false impossibility");
            if (expectWitness) {
                check(search.result());
                if (clock.published < 2) throw new AssertionError("no measured publication boundary at " + cut + " / " + lift);
            } else if (search.result() != null) {
                throw new AssertionError("unverified proposal crossed publication boundary");
            }
            return clock.published;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("search memory " + budget.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (boolean lift : new boolean[]{false, true}) {
            int firstPaid = run(lift, 0, true);
            run(lift, firstPaid - 1, false);
            run(lift, firstPaid, true);
        }
    }
}
