// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipeDomainTest.check;
import static org.cgse.core.CountProof.Verdict.*;

public final class CapturedIndependentProofTest {
    private static final long WORK = 2_000_000, BYTES = 32L << 20;

    public static void main(String[] args) throws IOException {
        separatedStock();
        sparseWitness();
        startupAndSeed();
        resources();
        System.out.println("CapturedIndependentProofTest passed");
    }

    private static CapturedRecipe.Input<String> choose(String... keys) {
        var options = Arrays.stream(keys).map(k -> new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(k, 1), null, false)).toList();
        return new CapturedRecipe.Input<>(1, options, CapturedRecipe.InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<String> recipe(String id, List<CapturedRecipe.Input<String>> slots, String... outputs) {
        return new CapturedCatalog.Entry<>(id, "binding-" + id, new CapturedRecipe<>(slots,
                Arrays.stream(outputs).map(k -> new CapturedRecipe.Amount<>(k, 1)).toList(), true, false));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, BYTES, () -> false, System::nanoTime);
    }

    private record Example(GraphPlan<String> plan, CapturedProof.Certificate proof, CapturedProof.Target subject) {
        CapturedProof.Replay replay() { return CapturedProof.verifyAgainst(proof, subject, WORK, BYTES); }
    }

    private static Example solve(CapturedCatalog<String> catalog, long amount, Map<String, Long> inventory,
                                 boolean preserve, boolean preview) {
        var b = budget();
        try (var w = catalog.begin("T", amount, inventory, preserve, true, b).conditionalPreviews(preview)) {
            var subject = w.proofTarget(WORK, BYTES);
            while (!w.step()) {}
            var x = new Example(w.result().plan(), w.certificate(WORK, BYTES), subject);
            var checked = x.replay();
            check(checked.anchored() && checked.coverage() == VERIFIED && checked.evidence() == VERIFIED &&
                    checked.checked().equals(x.proof.evidence().claims()), "replay " + checked + " for " + x.proof);
            return x;
        } finally {
            check(b.reservedBytes() == 0, "live claim leak");
        }
    }

    private static CapturedCatalog<String> shared() {
        var choose = choose("A", "B");
        return new CapturedCatalog<>(List.of(recipe("two", List.of(choose, choose), "T")));
    }

    private static void separatedStock() throws IOException {
        var input = shared();
        // Both slots are individually live. Either can use A. Spending A
        // twice is impossible. A componentwise optimistic reachability pass
        // alone cannot prove this.
        var stock = Map.of("A", 1L);
        var closed = solve(input, 1, stock, false, false);
        check(closed.plan.status().proof() == PlanningStatus.Proof.INFEASIBLE && closed.proof.witness() == null &&
                closed.replay().checked().equals(Set.of(ORIGINAL_INFEASIBLE)), "stock proof");
        var loan = solve(input, 1, stock, false, true);
        var c = loan.proof;
        var e = c.evidence();
        check(!c.coverage().complete() && c.witness() == null && loan.replay().conditional() == VERIFIED &&
                loan.replay().execution() == INCOMPLETE && e.bill().size() == 1 && e.bill().containsValue(ONE) &&
                !e.valuations().isEmpty() && e.claims().equals(Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO)) &&
                loan.plan.refillOptimality().equals(new GraphPlan.RefillOptimality(true, true)), "bill not certified " + loan);
        var file = Files.createTempFile("captured-stock-", ".cgd");
        try {
            CapturedProof.write(file, c);
            var restored = CapturedProof.read(file);
            check(restored.equals(c) && loan.replay().equals(CapturedProof.verifyAgainst(restored, loan.subject, WORK, BYTES)),
                    "nonportable mathematical evidence");
        } finally { Files.deleteIfExists(file); }

        var forged = new CapturedProof.Evidence(GraphMode.FULL, e.conditional(), e.bill(), e.claims(),
                List.of(new CapturedProof.Valuation(Map.of(c.request().target(), ONE), ZERO)));
        rejectEvidence(replace(c, forged), "free target");
        rejectEvidence(replace(c, new CapturedProof.Evidence(GraphMode.ACYCLIC, e.conditional(), e.bill(),
                e.claims(), e.valuations())), "acyclic proof promotion");
        rejectEvidence(replace(c, new CapturedProof.Evidence(GraphMode.FULL, e.conditional(),
                Map.of(e.bill().keySet().iterator().next(), TWO), e.claims(), e.valuations())), "excess loan");
        rejectEvidence(replace(c, new CapturedProof.Evidence(GraphMode.FULL, e.conditional(), e.bill(),
                e.claims(), List.of())), "assertion without price");
        // No materialized binding is needed to replay a stock cut.
        var stockProof = closed.proof;
        var noBindings = new CapturedProof.Certificate(stockProof.snapshot(), stockProof.request(),
                new CapturedCatalog.Coverage(0, List.of(), false), null, stockProof.evidence());
        check(CapturedProof.verifyAgainst(noBindings, closed.subject, WORK, BYTES).checked().contains(ORIGINAL_INFEASIBLE),
                "expansion mistaken for mathematical scope");
        var broader = new CapturedCatalog<>(List.of(recipe("two", List.of(choose("A", "B", "C"),
                choose("A", "B")), "T"), recipe("bonus", List.of(), "C")));
        var valid = solve(broader, 1, stock, false, true);
        check(valid.plan.status().executable() && valid.replay().execution() == VERIFIED, "omitted alternative is useful");
        rejectsSubject(noBindings, valid.subject);
        rejectsSubject(noBindings, new CapturedProof.Target(c.snapshot(), c.request(), GraphMode.ACYCLIC));
        var request = c.request();
        var changed = new CapturedProof.Request(request.target(), 1, Map.of(request.stock().keySet().iterator().next(), 2L),
                request.external(), request.requiredSeeds(), request.preserve(), request.forceCraft());
        rejectsSubject(noBindings, new CapturedProof.Target(c.snapshot(), changed, GraphMode.FULL));
        var withFreeOutput = new ArrayList<>(stockProof.snapshot().patterns());
        withFreeOutput.add(new CapturedProof.Pattern("free", "x", List.of(),
                List.of(new CapturedRecipe.Amount<>(request.target(), 1)), true, true));
        rejectEvidence(new CapturedProof.Certificate(new CapturedProof.Snapshot(c.snapshot().resources(), withFreeOutput, true),
                request, noBindings.coverage(), null, stockProof.evidence()), "unused producer unpriced");
        rejectEvidence(new CapturedProof.Certificate(new CapturedProof.Snapshot(c.snapshot().resources(), c.snapshot().patterns(), false),
                request, noBindings.coverage(), null, stockProof.evidence()), "capture truncated");
        var incomplete = new CapturedCatalog<>(List.of(recipe("two", List.of(choose("A", "B"), choose("A", "B")), "T")), false);
        var open = solve(incomplete, 1, stock, false, true);
        check(open.replay().checked().isEmpty() && !open.plan.status().executable() &&
                open.plan.status().model() == PlanningStatus.Model.INCOMPLETE, "host omissions");
    }

    private static void rejectsSubject(CapturedProof.Certificate c, CapturedProof.Target target) {
        var r = CapturedProof.verifyAgainst(c, target, WORK, BYTES);
        check(!r.anchored() && r.coverage() == INVALID && r.checked().isEmpty(), "accepted different order " + r);
    }

    private static CapturedProof.Certificate replace(CapturedProof.Certificate c, CapturedProof.Evidence e) {
        return new CapturedProof.Certificate(c.snapshot(), c.request(), c.coverage(), c.witness(), e);
    }

    private static void rejectEvidence(CapturedProof.Certificate c, String reason) {
        var r = CapturedProof.verify(c, WORK, BYTES);
        check(r.evidence() == INVALID && r.checked().isEmpty(), reason + " " + r);
    }

    private static void sparseWitness() {
        var slots = Collections.nCopies(72, choose("A", "B"));
        var input = new CapturedCatalog<>(List.of(recipe("large", slots, "T")));
        var ok = solve(input, 1, Map.of("B", 72L), false, false);
        var d = ok.proof.coverage().domains().get(0);
        check(ok.plan.status().executable() && ok.replay().execution() == VERIFIED && d.total().equals(ONE.shiftLeft(72)) &&
                d.expanded().signum() == 0 && d.additional().equals(List.of(d.total().subtract(ONE))), "sparse last binding " + d);
        var fail = solve(input, 1, Map.of(), false, false);
        check(fail.replay().checked().contains(ORIGINAL_INFEASIBLE), "empty order");
    }

    private static void startupAndSeed() {
        var loop = recipe("loop", List.of(choose("A"), choose("X", "Y")), "A", "T");
        var model = new CapturedCatalog<>(List.of(loop));
        var ok = solve(model, 3, Map.of("X", 4L, "A", 1L), true, true);
        check(ok.replay().checked().equals(Set.of(SEED_TYPES, SEED_PARETO)) &&
                ok.plan.seedOptimality().cardinalityProven() && ok.plan.seedOptimality().quantitiesParetoProven(), "borrow");
        var paid = solve(new CapturedCatalog<>(List.of(recipe("borrow", List.of(choose("A")), "T", "A"))),
                3, Map.of(), true, true);
        check(paid.replay().conditional() == VERIFIED && paid.replay().checked().equals(EnumSet.allOf(CapturedProof.Claim.class)),
                "refill and seed obligations");
        var c = ok.proof;
        int key = c.witness().seeds().keySet().iterator().next();
        var extra = new ArrayList<>(c.snapshot().patterns());
        extra.add(new CapturedProof.Pattern("spent", "other", List.of(new CapturedRecipe.Input<>(1, List.of(
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false)))),
                List.of(new CapturedRecipe.Amount<>(c.request().target(), 1)), true, true));
        var forged = new CapturedProof.Witness(c.witness().recipes(), c.witness().program(), c.witness().initial(), Map.of());
        rejectEvidence(new CapturedProof.Certificate(new CapturedProof.Snapshot(c.snapshot().resources(), extra, true),
                c.request(), c.coverage(), forged, c.evidence()), "unselected sink concealed real prefix loan");
    }

    private static void resources() {
        var catalog = shared();
        var b = budget();
        try (var w = catalog.begin("T", 1, Map.of("A", 1L), false, true, b).conditionalPreviews(true)) {
            boolean early = false;
            while (!w.step()) {
                var s = w.latest();
                if (s.plan() == null) continue;
                early |= !s.status().originalInfeasible() && !s.plan().missingExact().isEmpty();
                if (s.plan().refillOptimality() == null) continue;
                var partial = w.certificate(WORK, BYTES);
                check(early && s.status().originalInfeasible() && partial.evidence().claims().contains(REFILL_TYPES),
                        "no incremental publication");
                var answer = w.limited(b.exhausted(PlanningStatus.Stop.MEMORY_LIMIT, "test proof cut"));
                check(answer.plan().refillOptimality().cardinalityProven() &&
                        w.certificate(WORK, BYTES).evidence().claims().equals(partial.evidence().claims()), "lost paid bound");
                boolean checkedWord = false;
                for (long i = 1; i < 2000; i++) {
                    var cut = CapturedProof.verify(partial, i, BYTES);
                    check(cut.evidence() != INVALID, "checker cut rejected sound evidence");
                    checkedWord |= cut.conditional() == VERIFIED && cut.evidence() == INCOMPLETE;
                    if (cut.evidence() == VERIFIED) break;
                }
                check(checkedWord && CapturedProof.verify(partial, WORK, 1).checked().isEmpty(), "atomic replay budget");
                b.cancel();
                CapturedRecipeDomainTest.expect(CancellationException.class, b::checkpoint);
                check(w.latest().status().originalInfeasible(), "cancellation erased published evidence");
                return;
            }
            throw new AssertionError("no preterminal proof boundary");
        } finally { check(b.reservedBytes() == 0, "cut leak"); }
    }
}
