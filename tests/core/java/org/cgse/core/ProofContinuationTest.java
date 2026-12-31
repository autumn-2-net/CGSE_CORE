// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

public final class ProofContinuationTest {
    private static final long WORK = 1_000_000, BYTES = 16L << 20;
    private static final Set<Claim> ALL = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO, SEED_TYPES, SEED_PARETO);

    private static PlanningBudget account(long cost) {
        return new PlanningBudget(0, cost, cost, 8192, BYTES, () -> false, System::nanoTime);
    }

    private static void check(boolean pass, Object reason) {
        if (!pass) throw new AssertionError(reason);
    }

    private static void checkEvidence(Certificate c, Target scope, Set<Claim> expected) {
        var r = verifyAgainst(c, scope, WORK, BYTES);
        check(r.anchored() && r.evidence() == VERIFIED && r.checked().equals(expected), r + " vs " + expected);
        if (c.evidence().conditional() != null)
            check(r.execution() == INCOMPLETE && r.conditional() == VERIFIED, r);
    }

    private static Input<String> pick(long cost, String... options) {
        return new Input<>(1, Arrays.stream(options).map(key ->
                new Candidate<>(new Amount<>(key, cost), null, false)).toList(), InputMode.MIXED);
    }

    private static CapturedCatalog.Entry<String> rule(String name, List<Input<String>> inputs, Amount<String> output) {
        return new CapturedCatalog.Entry<>(name, name, new CapturedRecipe<>(inputs, List.of(output), true, false));
    }

    private static List<CapturedCatalog.Entry<String>> model() {
        return List.of(
                rule("grow", List.of(pick(4, "A")), new Amount<>("A", 5)),
                rule("fill", List.of(pick(1, "B", "C")), new Amount<>("A", 1)),
                rule("P", List.of(pick(1, "A"), pick(1, "C", "D")), new Amount<>("T", 1)),
                rule("feed", List.of(pick(1, "raw")), new Amount<>("C", 1)));
    }

    private static Certificate resume(Certificate base, Target input) throws Exception {
        var budget = account(WORK);
        var latest = base;
        var pool = Executors.newSingleThreadExecutor();
        try (var proof = new CapturedProofWork(input, base, budget, WORK, BYTES)) {
            boolean complete;
            do {
                complete = pool.submit(proof::step).get(10, TimeUnit.SECONDS);
                var next = proof.latest();
                if (next != latest) {
                    check(next.evidence().claims().containsAll(latest.evidence().claims()), next);
                    checkEvidence(next, input, next.evidence().claims());
                    latest = next;
                }
                if (!complete) complete = proof.step();
            } while (!complete);
            latest = proof.latest();
        } finally {
            pool.shutdownNow();
        }
        check(budget.reservedBytes() == 0, budget.reservedBytes());
        return latest;
    }

    private static void reject(Runnable task) {
        try {
            task.run();
            throw new AssertionError("accepted foreign or unchecked evidence");
        } catch (IllegalArgumentException expected) {}
    }

    private static void boundary(Target subject, Certificate bare, Certificate merged) {
        boolean intermediate = false;
        for (long cost = 1; cost <= 1024; cost = cost * 5 / 4 + 1) {
            var b = account(cost);
            var work = new CapturedProofWork(subject, merged, b, WORK, BYTES);
            try (work) {
                while (!work.step()) {}
            } catch (PlanningBudget.Exhausted stop) {
                check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT, stop);
            }
            var c = work.latest();
            checkEvidence(c, subject, c.evidence().claims());
            check(c.evidence().claims().containsAll(merged.evidence().claims()), c);
            check(c.evidence().bill().equals(bare.evidence().bill()) && b.reservedBytes() == 0, c);
            intermediate |= c.evidence().claims().size() > merged.evidence().claims().size() && !c.evidence().claims().equals(ALL);
        }
        check(intermediate, "no intermediate checked claim");
    }

    private static void interruptedReplacement(List<CapturedCatalog.Entry<String>> entries, Map<String, Long> stock) {
        var account = account(WORK);
        var required = Map.of("X", 1L);
        var owner = new CapturedCatalog<>(entries).begin("T", 4, stock, Set.of(), required, true, true, account)
                .exploreRefillAllocations();
        var scope = owner.proofTarget(WORK, BYTES);
        GraphPlan<String> priced = null;
        long revision = 0;
        try (owner) {
            while (!owner.step()) {
                var live = owner.latest();
                if (live.revision() == revision) continue;
                revision = live.revision();
                var plan = live.plan();
                if (plan == null) continue;
                if (priced == null && live.receipt() != null && !plan.seeds().equals(required) &&
                        live.receipt().claims().contains(REFILL_PARETO)) {
                    checkEvidence(live.receipt().certificate(WORK, BYTES), scope,
                            Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO));
                    priced = plan;
                }
                if (priced == null || !plan.missingExact().equals(priced.missingExact()) ||
                        !plan.initialExact().equals(priced.initialExact()) || !plan.seeds().equals(required)) continue;
                long search = account.searchWork(), compile = account.compilationWork();
                var result = owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT));
                check(result.plan() == owner.latest().plan() && PlanRetention.sameWitness(result.plan(), plan), result);
                check(search == account.searchWork() && compile == account.compilationWork(), "charged after cutoff");
                var old = priced;
                check(result.plan().alternatives().stream().anyMatch(p -> PlanRetention.sameWitness(p, old)),
                        "lost the previous priced word");
                AnytimeCaptureChecks.replay(result.plan(), stock, "T", 4);
                checkEvidence(owner.certificate(WORK, BYTES), scope, Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES));
                return;
            }
            throw new AssertionError("missing cross-source replacement");
        } finally {
            check(account.reservedBytes() == 0, account.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        var stock = Map.of("A", 1L, "B", 1L, "C", 2L, "D", 2L, "X", 1L);
        var billBudget = account(WORK);
        var entries = model();
        interruptedReplacement(entries, stock);
        var owner = new CapturedCatalog<>(entries).begin("T", 4, stock, Set.of(), Map.of("X", 1L), true, true, billBudget).exploreRefillAllocations();
        var input = owner.proofTarget(WORK, BYTES);
        try (owner) {
            while (!owner.step()) {}
        }
        // A two-key payment may lead while a one-key payment is archived.
        // Only the latter supports the types claim. Replay its own word, then
        // derive all bounds against the original, independently frozen target.
        var primary = owner.result().plan();
        var earned = EnumSet.copyOf(ALL);
        if (primary.missingExact().size() > 1) earned.remove(REFILL_TYPES);
        checkEvidence(owner.certificate(WORK, BYTES), input, earned);
        var cheapest = java.util.stream.Stream.concat(java.util.stream.Stream.of(primary), primary.alternatives().stream())
                .filter(p -> p.missingExact().size() == 1).findFirst().orElseThrow();
        check(cheapest.seeds().equals(Map.of("X", 1L)), cheapest.seeds());
        check(primary.alternatives().stream().anyMatch(p -> p.missingExact().equals(cheapest.missingExact()) &&
                p.initialExact().equals(cheapest.initialExact()) && p.seeds().containsKey("A")),
                "lost the earlier priced payment");
        AnytimeCaptureChecks.replay(cheapest, stock, "T", 4);
        var selected = new CapturedCatalog.Result<>(cheapest, owner.result().coverage());
        var offered = CapturedProof.capture(entries, true, "T", 4, stock, Set.of(), Map.of("X", 1L),
                true, true, GraphMode.FULL, selected, CapturedBounds.Facts.empty(), WORK, BYTES);
        var out = resume(offered, input);
        checkEvidence(out, input, ALL);
        var bare = new Certificate(out.snapshot(), out.request(), out.coverage(), null,
                new Evidence(GraphMode.FULL, out.evidence().conditional(), out.evidence().bill(), Set.of(), List.of()));
        checkEvidence(bare, input, Set.of());

        // A different proof path, with neither a physical word nor a binding report.
        var proofBudget = account(WORK);
        var cuts = new CapturedProofWork(input, proofBudget, WORK, BYTES);
        try (var scheduler = new PlanningScheduler(2, 4, 1, 100_000)) {
            check(scheduler.submit(cuts, proofBudget).get(15, TimeUnit.SECONDS) == cuts.latest(), "handoff");
        }
        var stockOnly = cuts.latest();
        checkEvidence(stockOnly, input, Set.of(ORIGINAL_INFEASIBLE));
        check(!stockOnly.evidence().valuations().isEmpty() && stockOnly.coverage().domains().isEmpty()
                && proofBudget.reservedBytes() == 0, stockOnly);
        var merged = merge(input, bare, stockOnly, WORK, BYTES);
        checkEvidence(merged, input, Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES));
        check(merge(input, merged, stockOnly, WORK, BYTES) == merged, "non-idempotent receipt");
        checkEvidence(merge(input, stockOnly, out, WORK, BYTES), input, Set.of(ORIGINAL_INFEASIBLE));
        var file = Files.createTempFile("continued-proof", ".bin");
        try {
            write(file, merged);
            var end = resume(read(file), input);
            checkEvidence(end, input, ALL);
            checkEvidence(merge(input, bare, end, WORK, BYTES), input, ALL);
        } finally {
            Files.deleteIfExists(file);
        }
        boundary(input, bare, merged);
        var b = bare.evidence();
        var forgery = new Certificate(bare.snapshot(), bare.request(), bare.coverage(), null,
                new Evidence(GraphMode.FULL, b.conditional(), Map.of(0, BigInteger.ONE), Set.of(), List.of()));
        reject(() -> merge(input, bare, forgery, WORK, BYTES));
        reject(() -> new CapturedProofWork(input, forgery, account(WORK), WORK, BYTES));
        var changed = new Target(input.snapshot(), input.request(), GraphMode.ACYCLIC);
        reject(() -> merge(changed, merged, stockOnly, WORK, BYTES));
        reject(() -> new CapturedProofWork(changed, account(WORK), WORK, BYTES));
        try {
            merge(input, bare, stockOnly, 1, BYTES);
            throw new AssertionError("merger ignored work limit");
        } catch (Limit expected) {}
        var tiny = new PlanningBudget(0, WORK, WORK, 8192, 1, () -> false, System::nanoTime);
        try (var limited = new CapturedProofWork(input, merged, tiny, WORK, BYTES)) {
            while (!limited.step()) {}
            check(limited.latest() == merged && tiny.reservedBytes() == 0, "workspace decline");
        }
        try {
            new CapturedProofWork(input, merged, tiny, WORK, 1).close();
            throw new AssertionError("admission ignored byte limit");
        } catch (Limit expected) {}
        check(tiny.reservedBytes() == 0, "failed admission");
        var stop = new AtomicBoolean();
        var ownerBudget = new PlanningBudget(0, WORK, WORK, 8192, BYTES, stop::get, System::nanoTime);
        var running = new CapturedProofWork(input, merged, ownerBudget, WORK, BYTES);
        check(!running.step(), "expected unprocessed rules");
        stop.set(true);
        try {
            while (!running.step()) {}
            throw new AssertionError("cancel ignored");
        } catch (CancellationException expected) {}
        check(running.latest() == merged && ownerBudget.reservedBytes() == 0, "cancelled proof lost evidence");
        checkEvidence(out, input, ALL);
        checkEvidence(merged, input, Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES));
        checkEvidence(bare, input, Set.of());
    }
}
