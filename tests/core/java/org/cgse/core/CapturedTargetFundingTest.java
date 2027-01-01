// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CountProof.Verdict.*;

/** A target supplied to start T -> 2T funds a physical word. Inventory
 * proofs may accompany it. Refill objectives keep target stock fixed. */
public final class CapturedTargetFundingTest {
    private static final long WORK = 1_000_000, MEMORY = 64L << 20;
    private static final Set<Claim> STOCK = Set.of(ORIGINAL_INFEASIBLE);

    private static PlanningBudget account(long work) {
        return new PlanningBudget(0, work, MEMORY, () -> false, System::nanoTime);
    }

    private static void require(boolean pass, Object detail) {
        if (!pass) throw new AssertionError(detail);
    }

    private static void check(Certificate value, Target target, Set<Claim> claims) {
        var replay = verifyAgainst(value, target, WORK, MEMORY);
        require(replay.anchored() && replay.coverage() == VERIFIED &&
                replay.execution() == INCOMPLETE && replay.evidence() == VERIFIED &&
                replay.conditional() == (value.evidence().conditional() == null ? INCOMPLETE : VERIFIED) &&
                replay.checked().equals(claims), replay);
    }

    private static Certificate advance(Target t, Certificate prior, int work) {
        var b = account(work);
        try (var task = prior == null ? new CapturedProofWork(t, b, WORK, MEMORY)
                : new CapturedProofWork(t, prior, b, WORK, MEMORY)) {
            var before = task.latest();
            while (true) {
                boolean done;
                try { done = task.step(); }
                catch (PlanningBudget.Exhausted stop) {
                    require(task.limited(stop) == task.latest(), "Lost published version");
                    done = true;
                }
                var value = task.latest();
                if (value != before) {
                    require(STOCK.containsAll(value.evidence().claims()), value);
                    check(value, t, value.evidence().claims());
                    before = value;
                }
                if (done) return task.result();
            }
        } finally { require(b.reservedBytes() == 0, "Leaked proof work"); }
    }

    private static Certificate invoice(Certificate base, Witness word, BigInteger quantity, Set<Claim> claims) {
        var extra = new Evidence(GraphMode.FULL, word, Map.of(base.request().target(), quantity), claims, List.of());
        return new Certificate(base.snapshot(), base.request(), base.coverage(), null, extra);
    }

    private static void reject(Certificate value, Target target, boolean physical) {
        var r = verifyAgainst(value, target, WORK, MEMORY);
        require(r.anchored() && r.evidence() == INVALID && r.checked().isEmpty() &&
                (!physical || r.conditional() == INVALID), r);
        try {
            merge(target, value, value, WORK, MEMORY);
            throw new AssertionError("Unreplayable evidence was admitted");
        } catch (IllegalArgumentException expected) { /* untrusted evidence */ }
    }

    private static void challenge(Certificate loan, Target target) throws Exception {
        check(loan, target, Set.of());
        var e = loan.evidence();
        var word = e.conditional();
        int key = target.request().target();
        require(e.bill().equals(Map.of(key, ONE)), e);
        var empty = new Witness(Map.of(), List.of(new Instruction(Kind.SEQUENCE, null, List.of(), 1)),
                Map.of(key, ONE), Map.of());
        reject(invoice(loan, empty, ONE, Set.of()), target, true);
        var padded = new Witness(word.recipes(), word.program(), Map.of(key, TWO), Map.of());
        reject(invoice(loan, padded, ONE, Set.of()), target, true);
        reject(invoice(loan, padded, TWO, Set.of()), target, true);

        var larger = new Request(key, 3, Map.of(), Set.of(), Map.of(), false, true);
        var shortOutput = new Certificate(loan.snapshot(), larger, loan.coverage(), null,
                invoice(loan, padded, TWO, Set.of()).evidence());
        reject(shortOutput, new Target(loan.snapshot(), larger, GraphMode.FULL), true);
        for (var claim : List.of(REFILL_TYPES, REFILL_PARETO, SEED_TYPES, SEED_PARETO)) {
            reject(invoice(loan, word, ONE, Set.of(ORIGINAL_INFEASIBLE, claim)), target, false);
        }
        var stock = advance(target, null, 100_000);
        check(stock, target, STOCK);
        var joined = merge(target, loan, stock, WORK, MEMORY);
        check(joined, target, STOCK);
        require(joined.evidence().bill().equals(e.bill()) && joined.evidence().conditional().equals(word), joined);
        var opposite = merge(target, stock, joined, WORK, MEMORY);
        check(opposite, target, STOCK);
        require(opposite.evidence().conditional() == null && opposite.evidence().bill().isEmpty(), opposite);

        var continued = advance(target, loan, 100_000);
        check(continued, target, STOCK);
        for (int work : new int[]{1, 2, 4, 16, 64}) {
            var cut = advance(target, loan, work);
            check(cut, target, cut.evidence().claims());
            require(STOCK.containsAll(cut.evidence().claims()) && cut.evidence().bill().equals(e.bill()), cut);
            check(advance(target, cut, 100_000), target, STOCK);
            check(advance(target, joined, work), target, STOCK);
        }

        var path = Files.createTempFile("target-startup-", ".cgd");
        try {
            write(path, joined);
            var copy = read(path);
            require(copy.equals(joined), "CGD round trip");
            check(copy, target, STOCK);
        } finally { Files.deleteIfExists(path); }
    }

    private static void checkGrowth() throws Exception {
        var row = new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("T", 1)), Map.of("T", 2L));
        var graph = new GraphCompiler<>(List.of(row));
        var b = account(WORK);
        var t = fixedTarget(graph, "T", 1, Map.of(), Set.of(), Map.of(), false, true, GraphMode.FULL, true, WORK, MEMORY);
        var task = new GraphPlanningWork<>(graph, "T", 1, Map.of(), false, true, b).missingPreview(true);
        try {
            while (!task.step()) {}
            var p = task.result();
            require(!p.status().executable() && p.missingExact().equals(Map.of("T", ONE)) &&
                    p.patternTimes().equals(Map.of("grow", 1L)) && p.refillOptimality() == null, p);
            PlanVerifier.verify(p.fundedForVerification());
            challenge(task.latest().receipt().certificate(WORK, MEMORY), t);
        } finally { task.close(); }
        require(b.reservedBytes() == 0, "Graph work leaked");

        var one = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("T", 1), null, false);
        var grow = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(one))),
                List.of(new CapturedRecipe.Amount<>("T", 2)), true, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("grow", "grow", grow)), true);
        var c = account(WORK);
        try (var job = catalog.begin("T", 1, Map.of(), false, true, c).conditionalPreviews(true)) {
            var goal = job.proofTarget(WORK, MEMORY);
            // Keep the unproved live prefix for the interruption, merge,
            // mutation and continuation tests. A finished stock search now
            // exports its refutation without assigning any refill objective.
            while (job.latest().receipt() == null) require(!job.step(), "no preview prefix");
            var first = job.latest().receipt();
            while (!job.step()) {}
            require(job.result().plan().refillOptimality() == null, job.result());
            challenge(first.certificate(WORK, MEMORY), goal);
            check(job.certificate(WORK, MEMORY), goal, STOCK);
            check(job.latest().receipt().certificate(WORK, MEMORY), goal, STOCK);
        }
        require(c.reservedBytes() == 0, "Catalog work leaked");
    }

    private static void bare(GraphMode mode, boolean force) {
        var b = account(WORK);
        try (var job = new CapturedCatalog<String>(List.of(), true)
                .begin("T", 1, Map.of(), false, force, b).graphMode(mode).conditionalPreviews(true)) {
            var goal = job.proofTarget(WORK, MEMORY);
            while (!job.step()) {}
            var p = job.result().plan();
            require(!p.status().executable() && p.refillOptimality() == null, p);
            if (!force) {
                require(p.missing().equals(Map.of("T", 1L)), p);
                Set<Claim> expected = mode == GraphMode.FULL ? STOCK : Set.of();
                check(job.certificate(WORK, MEMORY), goal, expected);
                check(job.latest().receipt().certificate(WORK, MEMORY), goal, expected);
            } else {
                var r = verifyAgainst(job.certificate(WORK, MEMORY), goal, WORK, MEMORY);
                require(r.execution() != VERIFIED && r.conditional() != VERIFIED, r);
            }
            if (mode == GraphMode.ACYCLIC) require(!job.latest().status().originalInfeasible(), job.latest());
        }
        require(b.reservedBytes() == 0, "Empty work leaked");
    }

    public static void main(String[] args) throws Exception {
        checkGrowth();
        for (var m : GraphMode.values()) for (boolean force : new boolean[]{false, true}) bare(m, force);
    }
}
