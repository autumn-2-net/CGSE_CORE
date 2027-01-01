// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A selected support may need the delivery key to start real production. */
public final class CapturedTargetAdvanceTest {
    private static final long WORK = 500_000, RAM = 32L << 20;
    private static final String T = "AaAa", R = "BBBB", S = "AaBB";

    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static PlanningBudget account() {
        return new PlanningBudget(0, WORK, WORK, 8192, RAM, () -> false, System::nanoTime);
    }

    private static Candidate<String> candidate(String key) {
        return new Candidate<>(new Amount<>(new String(key), 1), null, false);
    }

    private static void grow(boolean force, boolean reserve, Map<String, Long> stock) {
        var self = new Input<>(1, List.of(candidate(T)));
        var choice = new Input<>(1, List.of(candidate(R), candidate(S)));
        var grow = new CapturedRecipe<>(List.of(self, choice), List.of(new Amount<>(new String(T), 2)), true, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("gain", "gain", grow)));
        var b = account();
        var required = reserve ? Map.of(new String(T), 1L) : Map.<String, Long>of();
        try (var work = catalog.begin(new String(T), 1, stock, Set.of(), required, true, force, b)
                .conditionalPreviews(true)) {
            var request = work.proofTarget(WORK, RAM);
            while (!work.step()) {}
            var plan = work.result().plan();
            check(!plan.status().executable() && BigInteger.ONE.equals(plan.missingExact().get(T)), plan.missingExact());
            check(plan.missingExact().size() == (stock.isEmpty() ? 2 : 1), plan.missingExact());
            check(plan.refillOptimality() == null && plan.seedOptimality() == null, "loan optimized");
            var summary = SequenceSummary.of(plan.steps(), plan.recipes());
            check(summary.delta(T).signum() > 0 && summary.required(T).equals(BigInteger.ONE), plan.steps());
            check(PlanVerifier.initialExact(plan.steps(), plan.recipes(), T, 1, plan.seeds())
                    .equals(plan.initialExact()), "padded opening");
            var replay = verifyAgainst(work.certificate(WORK, RAM), request, WORK, RAM);
            check(replay.conditional() == VERIFIED && replay.execution() != VERIFIED &&
                    replay.checked().equals(Set.of(Claim.ORIGINAL_INFEASIBLE)), replay);
        }
        check(b.reservedBytes() == 0, "catalog leaked");
    }

    private static void funding(long requested, long borrowed, boolean accepted) {
        var grow = new GraphRecipe<>("gain", "gain", List.of(new GraphRecipe.Slot<>(new String(T), 1)), Map.of(T, 2L));
        var bill = new GraphPlan<>(new String(T), requested, false, new PlanStep.Batch("gain", 1),
                Map.of("gain", grow), Map.of(T, borrowed), Map.of(), Map.of(new String(T), borrowed),
                PlanningStatus.refill(false), 0, 0);
        var b = account();
        try (var check = PlanVerification.delivery(bill.fundedForVerification(), b, true)) {
            while (!check.step()) {}
            bill.retainNetPrefix(check);
        }
        check(bill.targetAdvanceVerified() == accepted, bill.initialExact());
        check(bill.withAlternatives(List.of()).targetAdvanceVerified() == accepted, "lost immutable receipt");
        var other = GraphPlan.ownedRefill(bill, new PlanStep.Batch("gain", 2), bill.recipes(),
                bill.initialExact(), bill.missingExact(), bill.status(), 0);
        check(!other.targetAdvanceVerified(), "different word borrowed the receipt");
        check(b.reservedBytes() == 0, "replay leaked");
    }

    public static void main(String[] args) {
        grow(true, true, Map.of());
        grow(true, true, Map.of(new String(R), 4L));
        // The support may prefer simply buying T. A separately paid growth
        // option still qualifies, the zero-action purchase does not.
        grow(false, false, Map.of());
        funding(1, 1, true);
        funding(1, 2, false);
        funding(2, 1, false);
    }
}
