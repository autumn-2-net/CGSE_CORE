// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.*;

/** The semantic subject includes the value of the target key, immutable
 * physical bindings, independently paid proof scope and objective. */
public final class PublicationBoundaryTest {
    static void check(boolean yes, Object reason) {
        if (!yes) throw new AssertionError(reason);
    }

    static final long WORK = 3_000_000, MEMORY = 32L << 20;
    static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 0, MEMORY, () -> false, System::nanoTime, true);
    }
    static GraphPlan<String> funded(String source, String target) {
        var id = "via" + source;
        var rec = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(source, 1)), Map.of(target, 1L));
        return new GraphPlan<>(target, 1, false, new PlanStep.Batch(id, 1), Map.of(id, rec),
                Map.of(source, 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
    }

    static void plan() {
        var primary = funded("A", new String("product"));
        var sibling = funded("B", new String("product"));
        var copy = funded("A", new String("product"));
        var other = GraphPlan.ownedRefill(copy, primary.steps(), primary.recipes(), primary.initialExact(),
                primary.missingExact(), primary.result(), 1);
        check(primary.target() != other.target() && PlanRetention.sameWitness(primary, other), "key fixture");
        var b = budget();
        for (var plan : List.of(primary, sibling)) {
            try (var verification = new PlanVerification<>(plan, b)) {
                while (!verification.step()) {}
                check(verification.provesNetPrefix(other) == (plan == primary), "wrong prefix subject");
                check(verification.verifiedDelta(other.target()).equals(BigInteger.ONE), "target delta");
            }
        }
        var owner = new PlanChannel<String>(1);
        owner.selectArchive(primary.withAlternatives(List.of(sibling)), true);
        owner.improve(other, true);
        check(PlanRetention.sameWitness(owner.latest().plan(), other), "lost primary");
        check(owner.latest().plan().alternatives().equals(List.of(sibling)), "lost approved alternative");
        check(owner.latest().plan().searchNodes() == 1, "metadata update dropped");
        owner.improve(copy, true);
        check(owner.latest().plan().alternatives().isEmpty(), "transplanted onto separately constructed program");
        check(b.reservedBytes() == 0, "prefix reservation");
    }

    static void catalog(boolean cut, boolean step) {
        var raw = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("raw", 1), null, false);
        var slot = new CapturedRecipe.Input<>(1, List.of(raw), CapturedRecipe.InputMode.INDIVISIBLE);
        var c = new CapturedRecipe<>(List.of(slot), List.of(new CapturedRecipe.Amount<>("product", 1)), true, false);
        var cat = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("R", "r", c)));
        var b = budget();
        try (var w = cat.begin("product", 1, Map.of(), false, true, b)) {
            while (w.latest().plan() == null) check(!w.step(), "missing intermediate publication");
            var published = w.latest();
            check(published.receipt() != null && published.receipt().claims().isEmpty(), "expected unproved preview");
            check(published.plan().missingExact().equals(Map.of("raw", BigInteger.ONE)), "wrong invoice");
            if (step) {
                check(!w.step(), "expected pending bound");
                check(w.latest() == published, "no new proof, yet another snapshot");
            }
            if (cut) {
                try {
                    b.charge(b.remainingWork() + 1);
                    throw new AssertionError("no cutoff");
                } catch (PlanningBudget.Exhausted exhausted) {
                    var first = w.limited(exhausted);
                    check(w.latest().revision() == published.revision() + 1, "extra publication during cutoff");
                    check(w.latest().receipt() == published.receipt(), "substituted unpaid proof");
                    check(PlanRetention.sameWitness(first.plan(), published.plan()), "lost approved bill");
                    check(w.limited(exhausted) == first, "second handoff");
                }
            } else {
                while (!w.step()) {}
                check(w.latest().receipt().claims().containsAll(Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO)),
                        "new facts were suppressed");
            }
        }
        check(b.reservedBytes() == 0, "publication reservation");
    }

    static void loan(boolean withClaim, boolean mixed) {
        var snap = new Snapshot(2, List.of(), true);
        var goal = new Request(0, 1, Map.of(), Set.of(), mixed ? Map.of(1, 1L) : Map.of(), false, false);
        var request = new Target(snap, goal, GraphMode.FULL);
        Map<Integer, BigInteger> bill = mixed ? Map.of(0, BigInteger.ONE, 1, BigInteger.ONE) : Map.of(0, BigInteger.ONE);
        var word = new Witness(Map.of(), List.of(new Instruction(Kind.SEQUENCE, null, List.of(), 1)), bill, goal.requiredSeeds());
        var e = new Evidence(GraphMode.FULL, word, bill, withClaim ? Set.of(ORIGINAL_INFEASIBLE) : Set.of(), List.of());
        var c = new Certificate(snap, goal, new CapturedCatalog.Coverage(0, List.of(), false), null, e);
        var b = budget();
        try (var w = new CapturedProofWork(request, c, b, WORK, MEMORY)) {
            if (withClaim) {
                check(w.step() && w.latest() == c && b.nodes() == 0 && b.peakBytes() == 0, "reopened settled loan");
            } else {
                while (!w.step()) check(!w.latest().evidence().claims().contains(ORIGINAL_INFEASIBLE), "extra proof turn");
            }
            var replay = verifyAgainst(w.latest(), request, WORK, MEMORY);
            check(replay.anchored() && replay.conditional() == VERIFIED && replay.execution() == INCOMPLETE &&
                    replay.evidence() == VERIFIED && replay.checked().equals(Set.of(ORIGINAL_INFEASIBLE)), replay);
            check(w.latest().evidence().bill().equals(bill), "changed target loan");
        }
        check(b.reservedBytes() == 0, "loan reservation");
    }

    public static void main(String[] args) {
        plan();
        for (boolean first : List.of(false, true)) for (boolean second : List.of(false, true)) {
            catalog(first, second);
            loan(first, second);
        }
    }
}
