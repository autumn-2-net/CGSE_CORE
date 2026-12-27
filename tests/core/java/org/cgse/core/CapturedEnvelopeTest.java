// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.Executors;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedRecipe.InputMode.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Concrete binding 0 needs H. A different pattern returns H only if H
 * was supplied to it. M cannot start the borrowed H cycle. Giving the
 * final slot another option changes all three payment obligations. */
public final class CapturedEnvelopeTest {
    private static final int A = 0, H = 1, M = 2, BY = 3, B = 4, T = 5;
    private static final long MEM = 32L << 20, WORK = 2_000_000;
    private static final Set<Claim> COST = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO);
    private static final Set<Claim> START = Set.of(SEED_TYPES, SEED_PARETO);

    private static Input<Integer> slot(boolean tools, int... ids) {
        var options = new ArrayList<Candidate<Integer>>();
        for (int key : ids)
            options.add(new Candidate<>(new Amount<>(key, tools ? 1 : 2), tools ? key : null, false));
        return new Input<>(1, options, INDIVISIBLE);
    }

    private static Target target(boolean alternate) {
        var rules = List.of(
                new Pattern("mill", "mill", List.of(slot(false, A), slot(true, H, M)),
                        List.of(new Amount<>(BY, 1)), true, true),
                new Pattern("form", "form", List.of(slot(false, A, B), slot(false, B), slot(true, M, H)),
                        List.of(new Amount<>(BY, 1)), true, true),
                new Pattern("finish", "finish", List.of(slot(false, B, A), alternate ? slot(true, H, M) : slot(true, H)),
                        List.of(new Amount<>(T, 1)), true, true));
        return new Target(new Snapshot(6, rules, true),
                new Request(T, 1, Map.of(A, 3L, M, 1L, BY, 3L, B, 3L), Set.of(), Map.of(), true, true), GraphMode.FULL);
    }

    private static Certificate invoice(Target scope) {
        var id = "finish#0";
        var job = new GraphRecipe<>(id, "finish", List.of(new GraphRecipe.Slot<>(B, 2, 0),
                new GraphRecipe.Slot<>(H, 1, 1)), Map.of(H, 1L, T, 1L));
        var word = new Witness(Map.of(id, job), List.of(new Instruction(Kind.BATCH, id, List.of(), 1)),
                Map.of(B, TWO, H, ONE), Map.of(H, 1L));
        var domain = new CapturedCatalog.DomainCoverage("finish", ONE,
                valueOf(scope.snapshot().patterns().get(2).inputs().get(1).candidates().size() * 2L), List.of(), true);
        return new Certificate(scope.snapshot(), scope.request(), new CapturedCatalog.Coverage(0, List.of(domain), false),
                null, new Evidence(scope.mode(), word, Map.of(H, ONE), Set.of(), List.of()));
    }

    private static Certificate stock(Target t) {
        return new Certificate(t.snapshot(), t.request(), new CapturedCatalog.Coverage(0, List.of(), false), null,
                new Evidence(t.mode(), null, Map.of(), Set.of(), List.of()));
    }

    private static Certificate with(Certificate input, Set<Claim> scope, List<Demand> basis) {
        var e = input.evidence();
        return new Certificate(input.snapshot(), input.request(), input.coverage(), input.witness(),
                new Evidence(e.mode(), e.conditional(), e.bill(), scope, List.of(), List.of(),
                        List.of(new Envelope(scope, basis))));
    }

    private static void check(boolean pass, Object info) {
        if (!pass) throw new AssertionError(info);
    }

    private static void rejected(Target target, Certificate cert) {
        var answer = verifyAgainst(cert, target, WORK, MEM);
        check(answer.evidence() == INVALID && answer.checked().isEmpty(), answer);
    }

    private static void valid(Target target, Certificate cert) {
        var answer = verifyAgainst(cert, target, WORK, MEM);
        check(answer.anchored() && answer.evidence() == VERIFIED && answer.checked().equals(cert.evidence().claims()), answer);
        if (!cert.evidence().bill().isEmpty())
            check(answer.conditional() == VERIFIED && answer.execution() != VERIFIED, answer);
    }

    private static PlanningBudget account(long work, long bytes) {
        return new PlanningBudget(0, work, work, 512, bytes, () -> false, System::nanoTime);
    }

    private static Certificate cover(Certificate input, Set<Integer> protectedKeys) {
        var budget = account(WORK, MEM);
        Certificate proof;
        try (var task = new CapturedEnvelope.Search(input, budget, protectedKeys)) {
            while (!task.step()) {}
            proof = task.result();
        }
        check(budget.reservedBytes() == 0 && proof != null, input);
        return proof;
    }

    private static void interruptions(Target target, Certificate before) throws Exception {
        var second = Executors.newSingleThreadExecutor();
        try {
            var baseline = account(WORK, MEM);
            Certificate full;
            try (var task = new CapturedProofWork(target, before, baseline, WORK, MEM)) {
                int position = 0;
                while (!((++position & 1) == 0 ? task.step() : second.submit(task::step).get())) {
                    check(task.latest().evidence().claims().containsAll(before.evidence().claims()), position);
                    check(position < 10_000, position);
                }
                full = task.latest();
            }
            valid(target, full);
            check(baseline.reservedBytes() == 0 && full.evidence().claims().containsAll(COST), full);
            for (long cap = 1; cap <= baseline.nodes(); cap++) {
                var budget = account(cap, MEM);
                var task = new CapturedProofWork(target, before, budget, WORK, MEM);
                try (task) {
                    while (!task.step()) {}
                } catch (PlanningBudget.Exhausted stop) {
                    check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT, stop);
                }
                valid(target, task.latest());
                check(task.latest().evidence().claims().containsAll(before.evidence().claims()), cap);
                check(budget.reservedBytes() == 0, cap);
            }
            for (long bytes : new long[]{1, 512, 2048, 8192, 16384}) {
                var budget = account(WORK, bytes);
                try (var task = new CapturedProofWork(target, before, budget, WORK, MEM)) {
                    while (!task.step()) {}
                    valid(target, task.latest());
                    check(task.latest().evidence().claims().containsAll(before.evidence().claims()), bytes);
                }
                check(budget.reservedBytes() == 0, bytes);
            }
        } finally {
            second.shutdownNow();
        }
    }

    public static void main(String[] args) throws Exception {
        var t = target(false);
        var invoice = invoice(t);
        var full = cover(invoice, Set.of(H, M));
        valid(t, full);
        check(full.evidence().claims().equals(EnumSet.allOf(Claim.class)), full);
        var basis = full.evidence().envelopes().get(0).basis();
        check(!basis.isEmpty(), basis);
        var seeds = with(invoice, START, basis);
        valid(t, seeds);
        var empty = stock(t);
        var ignored = merge(t, empty, seeds, WORK, MEM);
        check(ignored.evidence().claims().isEmpty() && ignored.evidence().envelopes().isEmpty(), ignored);
        var excluded = merge(t, empty, full, WORK, MEM);
        valid(t, excluded);
        check(excluded.evidence().claims().equals(Set.of(ORIGINAL_INFEASIBLE)), excluded);
        var joined = merge(t, seeds, excluded, WORK, MEM);
        check(joined.evidence().claims().containsAll(Set.of(REFILL_TYPES, ORIGINAL_INFEASIBLE, SEED_TYPES, SEED_PARETO)), joined);
        valid(t, joined);
        var altered = target(true);
        rejected(altered, full);
        rejected(altered, with(invoice(altered), COST, basis));
        rejected(t, with(invoice, COST, List.of()));
        rejected(t, with(invoice, COST, List.of(new Demand(-1, Map.of(), ZERO))));
        rejected(t, with(invoice, COST, List.of(new Demand(0, Map.of(), ONE.negate()))));
        rejected(t, with(invoice, COST, List.of(new Demand(0, Map.of(T, ONE.negate()), ZERO))));
        var restricted = new Target(t.snapshot(), t.request(), GraphMode.ACYCLIC);
        rejected(restricted, full);
        boolean survived = false, complete = false;
        for (long allowance = 1; allowance < 10_000; allowance++) {
            var answer = verifyAgainst(full, t, allowance, MEM);
            if (answer.evidence() == VERIFIED) { complete = true; break; }
            check(answer.evidence() == INCOMPLETE, answer);
            survived |= answer.conditional() == VERIFIED;
        }
        check(survived && complete, "physical receipt lost at interruption");
        var file = Files.createTempFile("cgse-cover-", ".cgd");
        try {
            write(file, full);
            check(Files.readAllBytes(file)[3] == '9', "wire version");
            var saved = read(file);
            valid(t, saved);
            check(saved.evidence().envelopes().equals(full.evidence().envelopes()), saved);
            var bytes = Files.readAllBytes(file);
            Files.write(file, Arrays.copyOf(bytes, bytes.length - 1));
            try { read(file); throw new AssertionError("truncated"); }
            catch (java.io.IOException expected) {}
        } finally { Files.deleteIfExists(file); }
        interruptions(t, joined);

        // Eighty independent choices with no matching input. An explicit
        // list of full assignments could not even be indexed by a long.
        var many = Collections.nCopies(80, slot(false, A, B));
        var wide = new Target(new Snapshot(6, List.of(
                new Pattern("bulk", "bulk", many, List.of(new Amount<>(T, 1)), true, true)), true),
                new Request(T, 1, Map.of(A, 1L), Set.of(), Map.of(), false, true), GraphMode.FULL);
        var wideProof = cover(stock(wide), null);
        check(wideProof.evidence().claims().equals(Set.of(ORIGINAL_INFEASIBLE)), wideProof);
        valid(wide, wideProof);
        check(wideProof.evidence().envelopes().get(0).basis().size() <= many.size() + 1, "binding expansion");
    }
}
