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
        return new PlanningBudget(0, WORK, WORK, 0, MEMORY, () -> false, System::nanoTime);
    }
    static GraphPlan<String> funded(String source, String target) {
        var id = "via" + source;
        var rec = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(source, 1)), Map.of(target, 1L));
        return new GraphPlan<>(target, 1, false, new PlanStep.Batch(id, 1), Map.of(id, rec),
                Map.of(source, 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
    }

    static void plan() {
        var primary = funded("A", new String("product"));
        var sibling = funded("B", new String("product"));
        var copy = funded("A", new String("product"));
        var other = GraphPlan.ownedRefill(copy, primary.steps(), primary.recipes(), primary.initialExact(),
                primary.missingExact(), primary.status(), 1);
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
        var loan = GraphPlan.ownedRefill(primary, primary.steps(), primary.recipes(), primary.initialExact(),
                primary.initialExact(), PlanningStatus.refill(false), 0);
        var alternative = GraphPlan.ownedRefill(sibling, sibling.steps(), sibling.recipes(), sibling.initialExact(),
                sibling.initialExact(), PlanningStatus.refill(false), 0);
        for (boolean exact : List.of(false, true)) {
            var channel = new PlanChannel<String>(1);
            channel.improve(loan, exact);
            check(channel.latest().plan().status().conditionalPreview(), "physical witness claimed infeasibility");
            channel.proveOriginal();
            channel.improve(alternative, exact);
            var live = channel.latest();
            check(live.status().originalInfeasible() && PlanRetention.sameWitness(live.plan(), alternative)
                    && live.status().preview() && live.status().equals(live.plan().status()) && live.plan().refillOptimality() == null, "bill changed the proof scope");
        }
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
                check(w.latest() == published, "no new proof, yet another snapshot " + published + " -> " + w.latest());
            }
            if (cut) {
                try {
                    b.charge(b.remainingWork() + 1);
                    throw new AssertionError("no cutoff");
                } catch (PlanningBudget.Exhausted exhausted) {
                    var first = w.limited(exhausted);
                    check(w.latest().revision() == published.revision() + 1, "extra publication during cutoff " + published + " -> " + w.latest());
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

    static void lateReceipt() {
        var recipe = new CapturedRecipe<>(List.of(port("R")), List.of(new CapturedRecipe.Amount<>("T", 1)), true, false);
        var entries = List.of(new CapturedCatalog.Entry<>("make", "p", recipe));
        var order = new CapturedBounds.Order<>("T", 1L, Map.of(), Set.of(), Map.of(), true);
        var catalog = new CapturedCatalog<>(entries);
        var budget = budget();
        try (var work = catalog.begin("T", 1, Map.of(), false, true, budget)) {
            var target = work.proofTarget(WORK, MEMORY);
            var owner = new PlanChannel<String>(1);
            work.forward(owner, PlanChannel.Scope.EXACT);
            while (!work.step()) {}
            var paid = owner.latest();
            var claims = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO);
            check(paid.receipt().claims().equals(claims) && paid.status().originalInfeasible(), "control");

            // A second publisher verified the same word before certification.
            // Releasing that callback later may not erase the paid certificate.
            var stale = paid.plan().reported(PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
            var delayed = new PlanChannel<String>(1);
            delayed.capture(new Subject<>(entries, true, order, false, GraphMode.FULL));
            delayed.publish(new CapturedCatalog.Result<>(stale, work.result().coverage()), CapturedBounds.Facts.empty());
            delayed.forward(owner, PlanChannel.Scope.EXACT);
            check(owner.latest().receipt().claims().equals(claims), "weaker callback replaced checked evidence");
            // A restricted archive may update the same physical primary.
            // Preserve the receiver's own proof, without sharing it with the options.
            owner.selectArchive(stale.withAlternatives(List.of(stale)), false);
            var updated = owner.latest();
            check(!updated.plan().status().conditionalPreview() && updated.status().originalInfeasible() &&
                    updated.receipt() == paid.receipt() && updated.plan().alternatives().get(0).status().conditionalPreview(),
                    "same-word subset update demoted the original proof or promoted a sibling");
            var answer = owner.settle(stale, PlanningStatus.Stop.COMPLETED, PlanningStatus.Model.COMPLETE);
            var latest = owner.latest();
            check(answer == latest.plan() && !answer.status().conditionalPreview() && latest.status().originalInfeasible() &&
                    latest.originalReceipt() == paid.originalReceipt(), "settlement downgraded proof status");
            var replay = verifyAgainst(latest.receipt().certificate(WORK, MEMORY), target, WORK, MEMORY);
            check(replay.anchored() && replay.conditional() == VERIFIED && replay.checked().equals(claims), replay);
        }
        check(budget.reservedBytes() == 0, "callback reservation");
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

    static CapturedRecipe.Input<String> port(String key) {
        var candidate = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(new String(key), 1), null, false);
        return new CapturedRecipe.Input<>(1, List.of(candidate), CapturedRecipe.InputMode.INDIVISIBLE);
    }

    static void liveLoan(boolean cut, boolean mixed) {
        // T -> 2T needs a starter even when it could pay that loan back.
        var inputs = mixed ? List.of(port("T"), port("R")) : List.of(port("T"));
        var recipe = new CapturedRecipe<>(inputs, List.of(new CapturedRecipe.Amount<>("T", 2)), true, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("grow", "g", recipe)));
        var b = budget();
        try (var w = catalog.begin(new String("T"), 1, Map.of(), Set.of(), Map.of("T", 1L), true, true, b)
                .conditionalPreviews(true)) {
            var target = w.proofTarget(WORK, MEMORY);
            boolean done = false;
            // An inventory proof can precede the first paid word. Observe
            // the tighter loan itself, independent of which event came first.
            var bill = mixed ? Map.of("T", BigInteger.ONE, "R", BigInteger.ONE) : Map.of("T", BigInteger.ONE);
            while (!done && (w.latest().plan() == null || !w.latest().plan().missingExact().equals(bill))) {
                var old = w.latest();
                done = w.step();
                if (old.status().originalInfeasible()) check(w.latest().status().originalInfeasible(), "stock proof retracted");
            }
            var issued = w.latest();
            check(issued.plan().missingExact().equals(bill) && !issued.plan().status().conditionalPreview(),
                    "unconfirmed or missing loan");
            check(issued.receipt() != null, "missing loan receipt");
            if (cut) {
                check(!done && issued.receipt().claims().isEmpty(), "no interruptible stock query");
                try {
                    b.charge(b.remainingWork() + 1);
                    throw new AssertionError("no cutoff");
                } catch (PlanningBudget.Exhausted exhausted) {
                    check(PlanRetention.sameWitness(issued.plan(), w.limited(exhausted).plan()), "lost loan");
                }
            } else {
                while (!done) done = w.step();
            }
            var latest = w.latest();
            check(latest.plan().missingExact().equals(bill) && latest.plan().refillOptimality() == null &&
                    latest.plan().seedOptimality() == null, "target loan made optimal");
            var expected = cut ? Set.<Claim>of() : Set.of(ORIGINAL_INFEASIBLE);
            var proof = w.certificate(WORK, MEMORY);
            var replay = verifyAgainst(proof, target, WORK, MEMORY);
            check(replay.anchored() && replay.execution() == INCOMPLETE && replay.conditional() == VERIFIED &&
                    replay.evidence() == VERIFIED && replay.checked().equals(expected), replay);
            check(latest.receipt().claims().equals(expected), "proof not handed off");
            var next = budget();
            try (var more = new CapturedProofWork(target, proof, next, WORK, MEMORY)) {
                if (cut) {
                    while (!more.step()) {}
                    check(verifyAgainst(more.latest(), target, WORK, MEMORY).checked().equals(Set.of(ORIGINAL_INFEASIBLE)),
                            "no original stock proof on resume");
                } else check(more.step() && more.latest() == proof && next.nodes() == 0, "reopened completed proof");
            }
            check(next.reservedBytes() == 0, "resumed loan reservation");
        }
        check(b.reservedBytes() == 0, "live loan reservation");
    }

    public static void main(String[] args) {
        plan();
        lateReceipt();
        for (boolean first : List.of(false, true)) for (boolean second : List.of(false, true)) {
            catalog(first, second);
            loan(first, second);
            liveLoan(first, second);
        }
    }
}
