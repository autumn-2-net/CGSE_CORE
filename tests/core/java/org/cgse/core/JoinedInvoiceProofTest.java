// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;

/** Two cuts exclude different one-key invoices. Neither cut, nor their
 * price sum alone, proves that BOTH types are necessary at once. */
public final class JoinedInvoiceProofTest {
    static final long WORK = 2_000_000, BYTES = 16L << 20;
    static final int T = 0, A = 1, B = 2;
    static final Set<Claim> ORIGINAL = Set.of(ORIGINAL_INFEASIBLE);
    static final Set<Claim> BOTH = Set.of(ORIGINAL_INFEASIBLE, REFILL_PARETO, REFILL_TYPES);

    private static Certificate input(List<Valuation> cuts, Set<Claim> claims) {
        var inputs = new ArrayList<Input<Integer>>();
        var slots = new ArrayList<GraphRecipe.Slot<Integer>>();
        for (var k : List.of(A, A, B, B)) {
            inputs.add(new Input<>(1, List.of(new Candidate<>(new Amount<>(k, 1), null, false))));
            slots.add(new GraphRecipe.Slot<>(k, 1, slots.size()));
        }
        var r = new Pattern("r", "r", inputs, List.of(new Amount<>(T, 1)), true, true);
        var word = new Witness(Map.of("r#0", new GraphRecipe<>("r#0", "r", slots, Map.of(T, 1L))),
                List.of(new Instruction(Kind.BATCH, "r#0", List.of(), 1)), Map.of(A, TWO, B, TWO), Map.of());
        var request = new Request(T, 1, Map.of(A, 1L, B, 1L), Set.of(), Map.of(), false, true);
        var coverage = new CapturedCatalog.DomainCoverage("r", ONE, ONE, List.of(), true);
        return new Certificate(new Snapshot(3, List.of(r), true), request,
                new CapturedCatalog.Coverage(1, List.of(coverage), true), null,
                new Evidence(GraphMode.FULL, word, Map.of(A, ONE, B, ONE), claims, cuts));
    }

    private static void check(Target target, Certificate proof, Set<Claim> expected) {
        var r = verifyAgainst(proof, target, WORK, BYTES);
        if (!r.anchored() || r.conditional() != CountProof.Verdict.VERIFIED ||
                r.evidence() != CountProof.Verdict.VERIFIED || !r.checked().equals(expected))
            throw new AssertionError("lost complementary cut " + r + " vs " + expected);
    }

    private static void resume(Target target, Certificate proof) {
        var budget = new PlanningBudget(0, WORK, WORK, 8192, BYTES, () -> false, System::nanoTime);
        try (var work = new CapturedProofWork(target, proof, budget, WORK, BYTES)) {
            while (!work.step()) {}
            check(target, work.latest(), BOTH);
        }
        if (budget.reservedBytes() > 0) throw new AssertionError("cut memory");
    }

    private static Input<Integer> choices(int... keys) {
        var candidates = new ArrayList<Candidate<Integer>>();
        for (int k : keys) candidates.add(new Candidate<>(new Amount<>(k, 1), null, false));
        return new Input<>(1, candidates);
    }

    // Either A or B must be bought. The other input can be made, but
    // even buying arbitrary amounts of A and B cannot pay its price.
    private static void disjoint() {
        int c = 3, d = 4, f = 5, g = 6;
        var r = new Pattern("r", "r", List.of(choices(A, B), choices(c, d)), List.of(new Amount<>(T, 1)), true, true);
        var left = new Pattern("l", "l", List.of(choices(f)), List.of(new Amount<>(c, 1)), true, true);
        var right = new Pattern("h", "h", List.of(choices(g)), List.of(new Amount<>(d, 1)), true, true);
        var slots = List.of(new GraphRecipe.Slot<>(A, 1, 0), new GraphRecipe.Slot<>(c, 1, 1));
        var word = new Witness(Map.of("r#0", new GraphRecipe<>("r#0", "r", slots, Map.of(T, 1L))),
                List.of(new Instruction(Kind.BATCH, "r#0", List.of(), 1)), Map.of(A, ONE, c, ONE), Map.of());
        var request = new Request(T, 1, Map.of(), Set.of(), Map.of(), false, true);
        var coverage = new CapturedCatalog.DomainCoverage("r", ONE, valueOf(4), List.of(), true);
        var physical = new CapturedCatalog.Coverage(1, List.of(coverage), false);
        var snapshot = new Snapshot(7, List.of(r, left, right), true);
        var cuts = List.of(new Valuation(Map.of(c, ONE, d, ONE, f, ONE, g, ONE), ONE));
        var bill = Map.of(A, ONE, c, ONE);
        var target = new Target(snapshot, request, GraphMode.FULL);
        var full = new Evidence(GraphMode.FULL, word, bill, BOTH, cuts);
        check(target, new Certificate(snapshot, request, physical, null, full), BOTH);
        for (var prefix : List.of(ORIGINAL, Set.of(ORIGINAL_INFEASIBLE, REFILL_PARETO))) {
            var partial = new Evidence(GraphMode.FULL, word, bill, prefix, cuts);
            var proof = new Certificate(snapshot, request, physical, null, partial);
            check(target, proof, prefix);
            resume(target, proof);
        }
    }

    public static void main(String[] args) {
        disjoint();
        var a = new Valuation(Map.of(A, ONE), TWO);
        var b = new Valuation(Map.of(B, ONE), TWO);
        var left = input(List.of(a), ORIGINAL);
        var right = input(List.of(b), ORIGINAL);
        var target = new Target(left.snapshot(), left.request(), GraphMode.FULL);
        check(target, input(List.of(a, b), BOTH), BOTH);
        check(target, left, ORIGINAL);
        check(target, right, ORIGINAL);
        for (var prices : List.of(List.of(a, b), List.of(b, a))) {
            resume(target, input(prices, ORIGINAL));
            resume(target, input(prices, Set.of(ORIGINAL_INFEASIBLE, REFILL_PARETO)));
        }
        for (boolean reverse : List.of(false, true)) {
            var receiver = reverse ? right : left;
            var contribution = reverse ? left : right;
            var joined = merge(target, receiver, contribution, WORK, BYTES);
            if (joined.evidence().valuations().size() != 2 ||
                    merge(target, joined, contribution, WORK, BYTES) != joined)
                throw new AssertionError("price union is not idempotent");
            resume(target, joined);
        }
    }
}
