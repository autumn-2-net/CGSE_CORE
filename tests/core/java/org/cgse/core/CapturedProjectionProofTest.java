// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedRecipe.InputMode.*;
import static org.cgse.core.CountProof.Verdict.*;

/** One batch needs A, B and either 2A or 2B, with A2 B2 held.
 * Both choices fit separately. A half/half fractional mixture balances
 * every material, but no integral stack can fit after the fixed debits.
 * A mixed slot, or a single extra A, actually permits delivery. */
public final class CapturedProjectionProofTest {
    private static final int T = 0, A = 1, B = 2, C = 3, D = 4;
    private static final long WORK = 2_000_000, BYTES = 32L << 20;
    private static final Set<Claim> ALL = Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES, REFILL_PARETO);

    private static Input<Integer> take(long copies, InputMode mode, int... choices) {
        return new Input<>(copies, Arrays.stream(choices).mapToObj(k ->
                new Candidate<>(new Amount<>(k, 1), null, false)).toList(), mode);
    }

    private static Target model(InputMode mode, boolean extra, int padding) {
        var slots = new ArrayList<>(List.of(take(2, mode, A, B), take(1, MIXED, A), take(1, MIXED, B)));
        for (int i = 0; i < padding; i++) slots.add(take(1, INDIVISIBLE, C, D));
        var recipe = new Pattern("r", "r", slots, List.of(new Amount<>(T, 1)), true, true);
        var stock = Map.of(A, extra ? 3L : 2L, B, 2L, C, 100L, D, 100L);
        return new Target(new Snapshot(5, List.of(recipe), true),
                new Request(T, 1, stock, Set.of(), Map.of(), false, true), GraphMode.FULL);
    }

    private static void check(boolean pass, Object error) {
        if (!pass) throw new AssertionError(error);
    }

    private static Certificate resume(Target input, Certificate start, long work) {
        var b = new PlanningBudget(0, work, work, 8192, BYTES, () -> false, System::nanoTime);
        var proof = start == null ? new CapturedProofWork(input, b, WORK, BYTES)
                : new CapturedProofWork(input, start, b, WORK, BYTES);
        try (proof) {
            var prior = proof.latest();
            while (!proof.step()) {
                var now = proof.latest();
                if (prior != now) {
                    check(now.evidence().claims().containsAll(prior.evidence().claims()), now);
                    checked(input, now);
                    prior = now;
                }
            }
        } catch (PlanningBudget.Exhausted stop) {
            check(stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT, stop);
        }
        check(b.reservedBytes() == 0, "workspace leak");
        checked(input, proof.latest());
        return proof.latest();
    }

    private static void checked(Target input, Certificate c) {
        var report = verifyAgainst(c, input, WORK, BYTES);
        check(report.anchored() && report.evidence() == VERIFIED && report.checked().equals(c.evidence().claims()), report);
    }

    private static Certificate grant(Target input) {
        var debit = List.of(new GraphRecipe.Slot<>(A, 2, 0), new GraphRecipe.Slot<>(A, 1, 1),
                new GraphRecipe.Slot<>(B, 1, 2));
        var recipe = new GraphRecipe<>("r#0", "r", debit, Map.of(T, 1L));
        var word = new Witness(Map.of("r#0", recipe), List.of(new Instruction(Kind.BATCH, "r#0", List.of(), 1)),
                Map.of(A, valueOf(3), B, ONE), Map.of());
        var dom = new CapturedCatalog.DomainCoverage("r", ONE, TWO, List.of(), true);
        return new Certificate(input.snapshot(), input.request(), new CapturedCatalog.Coverage(1, List.of(dom), false),
                null, new Evidence(GraphMode.FULL, word, Map.of(A, ONE), Set.of(), List.of()));
    }

    private static void live(Target model, boolean shortfall) {
        live(model, shortfall, Set.of());
        if (shortfall) {
            live(model, true, Set.of("capture.price_lp", "capture.word_price"));
            live(model, true, Set.of("capture.price_lp", "capture.word_price", "capture.projection"));
        }
    }

    private static void live(Target model, boolean shortfall, Set<String> disabled) {
        var r = model.snapshot().patterns().get(0);
        var recipe = new CapturedRecipe<>(r.inputs(), r.outputs(), r.external(), false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("r", "r", recipe)));
        var b = new PlanningBudget(0, WORK, WORK, 8192, BYTES, () -> false, System::nanoTime).disableAlgorithms(disabled);
        b.enableAlgorithmMetrics();
        var job = catalog.begin(T, 1, model.request().stock(), false, true, b).conditionalPreviews(true);
        var anchor = job.proofTarget(WORK, BYTES);
        try (job) {
            while (!job.step()) {}
        }
        var snap = job.latest();
        var receipt = snap.receipt().certificate(WORK, BYTES);
        checked(anchor, receipt);
        check(Collections.disjoint(disabled, b.algorithmMetrics().algorithms().keySet()), disabled);
        check(b.reservedBytes() == 0, "live workspace retained");
        if (shortfall) {
            if (disabled.contains("capture.projection")) {
                check(!snap.plan().status().executable() && !snap.plan().missingExact().isEmpty(), snap);
                check(receipt.evidence().projections().isEmpty() && !snap.status().originalInfeasible(), receipt);
                return;
            }
            check(!snap.plan().status().executable() && snap.status().originalInfeasible() && snap.originalReceipt() != null, snap);
            var shortage = snap.originalReceipt().certificate(WORK, BYTES);
            checked(anchor, shortage);
            check(shortage.witness() == null && shortage.evidence().conditional() == null &&
                    shortage.evidence().claims().equals(Set.of(ORIGINAL_INFEASIBLE)), shortage);
            check(receipt.evidence().claims().equals(ALL), receipt);
        } else check(snap.plan().status().executable() && !snap.status().originalInfeasible(), snap);
    }

    private static void handoff(Target input, Certificate credit) {
        var other = Set.of("capture.price_lp", "capture.word_price", "capture.envelope");
        var account = new PlanningBudget(0, WORK, WORK, 0, BYTES, () -> false, () -> 0L).disableAlgorithms(other);
        account.enableAlgorithmMetrics();
        Certificate first;
        try (var proof = new CapturedProofWork(input, credit, account, WORK, BYTES)) {
            while (!proof.latest().evidence().claims().contains(ORIGINAL_INFEASIBLE))
                check(!proof.step(), "missed the first stock discharge");
            first = proof.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT));
        }
        checked(input, first);
        check(first.evidence().claims().equals(Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES)), first);
        check(account.reservedBytes() == 0 && account.algorithmMetrics().algorithms()
                .get("capture.projection").events().containsKey(AlgorithmEvent.PROOF), account.algorithmMetrics());
        var disabled = new HashSet<>(other);
        disabled.add("capture.projection");
        // Removing the only unit yields exactly the checked stock box.
        // Resume can reuse these rows with every search strategy disabled.
        for (var prior : List.of(credit, first)) {
            var b = new PlanningBudget(0, WORK, WORK, 0, BYTES, () -> false, () -> 0L).disableAlgorithms(disabled);
            b.enableAlgorithmMetrics();
            try (var resumed = new CapturedProofWork(input, prior, b, WORK, BYTES)) {
                while (!resumed.step()) {}
                checked(input, resumed.latest());
                var evidence = resumed.latest().evidence();
                check(evidence.claims().equals(prior == first ? ALL : Set.of()), evidence);
                if (prior == first) check(evidence.projections().size() == 2 &&
                        evidence.projections().get(0).rows().equals(evidence.projections().get(1).rows()), evidence);
            }
            check(Collections.disjoint(disabled, b.algorithmMetrics().algorithms().keySet()), disabled);
            check(b.reservedBytes() == 0, "resumed workspace retained");
        }
    }

    // A missing self-returning tool has no net debit. The integer
    // projection cannot refute a tool-free start. Conversely the firing cap
    // misses the whole-stack conflict. Both constraints must participate
    // even when the key needing an integer proof was visited first.
    private static void complementary(int raw, int tool) {
        var pattern = new Pattern("p", "p", List.of(take(2, INDIVISIBLE, raw, B),
                take(1, MIXED, raw), take(1, MIXED, B), take(1, MIXED, tool)),
                List.of(new Amount<>(T, 1), new Amount<>(tool, 1)), true, true);
        var order = new Target(new Snapshot(4, List.of(pattern), true),
                new Request(T, 1, Map.of(raw, 2L, B, 2L), Set.of(), Map.of(), false, true), GraphMode.FULL);
        var bound = new GraphRecipe<>("p#0", "p", List.of(new GraphRecipe.Slot<>(raw, 2, 0),
                new GraphRecipe.Slot<>(raw, 1, 1), new GraphRecipe.Slot<>(B, 1, 2),
                new GraphRecipe.Slot<>(tool, 1, 3)), Map.of(T, 1L, tool, 1L));
        var word = new Witness(Map.of("p#0", bound), List.of(new Instruction(Kind.BATCH, "p#0", List.of(), 1)),
                Map.of(raw, valueOf(3), B, ONE, tool, ONE), Map.of());
        var dom = new CapturedCatalog.DomainCoverage("p", ONE, TWO, List.of(), true);
        var proof = new Certificate(order.snapshot(), order.request(), new CapturedCatalog.Coverage(1, List.of(dom), false),
                null, new Evidence(GraphMode.FULL, word, Map.of(raw, ONE, tool, ONE), Set.of(), List.of()));
        var done = resume(order, proof, WORK);
        check(done.evidence().claims().contains(REFILL_PARETO), done.evidence());
        check(done.evidence().projections().stream().anyMatch(p ->
                p.claim() == REFILL_PARETO && p.key() == raw), done.evidence());

        // The cheaper stock cut is independent of the later count proof.
        // Exhaust storage exactly before its workspace becomes available.
        boolean partial = false;
        for (int bytes = 256; bytes < BYTES; bytes *= 2) {
            var state = verifyAgainst(done, order, WORK, bytes);
            if (state.evidence() == INCOMPLETE && state.checked().contains(ORIGINAL_INFEASIBLE)) {
                check(state.conditional() == VERIFIED && !state.checked().contains(REFILL_PARETO), state);
                partial = true;
            }
        }
        check(partial, "lost checked stock evidence at a verifier boundary");
    }

    private static void reject(Target input, Certificate c, List<Projection<Integer>> cut) {
        var e = c.evidence();
        var forged = new Certificate(input.snapshot(), input.request(), c.coverage(), null,
                new Evidence(GraphMode.FULL, e.conditional(), e.bill(), e.claims(), e.valuations(), cut));
        var report = verifyAgainst(forged, input, WORK, BYTES);
        check(report.anchored() && report.evidence() == INVALID, "false implication " + report);
    }

    // The CGD7 incidence list has one equation per slot, even when two
    // slots offer the same alternatives in different orders.
    private static Certificate literal(Target input) {
        var q = input.request();
        var order = new CapturedBounds.Order<>(q.target(), q.amount(), q.stock(), q.external(), q.requiredSeeds(), q.forceCraft());
        var rows = new CapturedCountProjection<>(order, ignored -> {}, ignored -> true, false);
        for (var p : input.snapshot().patterns()) check(rows.add(
                new CapturedBounds.Rule<>(p.inputs(), p.outputs(), p.external())), "literal allocation");
        rows.seal();
        rows.index();
        var tape = new ArrayList<Integer>();
        var run = rows.new Check(Map.of(), null, null);
        while (!run.step()) if (run.tightening) tape.add(run.rowIndex);
        check(run.blocked && !rows.pooled(), "expected a CGD7 proof");
        tape.add(run.rowIndex);
        var proof = new Certificate(input.snapshot(), q, new CapturedCatalog.Coverage(0, List.of(), false), null,
                new Evidence(GraphMode.FULL, null, Map.of(), Set.of(ORIGINAL_INFEASIBLE), List.of(),
                        List.of(new Projection<>(ORIGINAL_INFEASIBLE, null, tape))));
        checked(input, proof);
        return proof;
    }

    private static void equivalentSlots() {
        // A3 B3 fund six individual units but only two whole pairs.
        // The two other patterns give both raw materials unit gcd one.
        for (var mode : List.of(INDIVISIBLE, MIXED)) {
            var slots = List.of(take(2, mode, A, B), take(2, mode, B, A), take(2, mode, A, B));
            var choices = List.of(new Pattern("goal", "target", slots, List.of(new Amount<>(T, 1)), true, true),
                    new Pattern("a", "a", List.of(take(1, MIXED, A)), List.of(new Amount<>(C, 1)), true, true),
                    new Pattern("b", "b", List.of(take(1, MIXED, B)), List.of(new Amount<>(D, 1)), true, true));
            var target = new Target(new Snapshot(5, choices, true),
                    new Request(T, 1, Map.of(A, 3L, B, 3L), Set.of(), Map.of(), false, true), GraphMode.FULL);
            var proof = resume(target, null, WORK);
            if (mode == MIXED) {
                check(proof.evidence().claims().isEmpty(), proof);
                live(target, false);
            } else {
                check(proof.evidence().claims().equals(Set.of(ORIGINAL_INFEASIBLE)), proof);
                check(proof.evidence().projections().size() == 1, proof);
                var cut = proof.evidence().projections().get(0);
                check(cut.pooled(), cut);
                reject(target, proof, List.of(new Projection<>(cut.claim(), null, cut.rows())));
                reject(target, proof, List.of(new Projection<>(cut.claim(), null,
                        cut.rows().subList(0, cut.rows().size() - 1), true)));
            }
        }
    }

    public static void main(String[] args) throws Exception {
        equivalentSlots();
        var input = model(INDIVISIBLE, false, 0);
        var original = resume(input, null, WORK);
        var evidence = original.evidence();
        check(evidence.claims().equals(Set.of(ORIGINAL_INFEASIBLE)) && evidence.projections().size() == 1, evidence);
        check(original.coverage().domains().isEmpty() && evidence.valuations().isEmpty(), original);
        var cut = evidence.projections().get(0);
        var ids = cut.rows();
        check(ids.size() > 1, cut);
        reject(input, original, List.of());
        reject(input, original, List.of(new Projection<>(cut.claim(), null, ids.subList(0, ids.size() - 1))));
        reject(input, original, List.of(new Projection<>(cut.claim(), null, List.of(Integer.MAX_VALUE))));
        reject(input, original, List.of(new Projection<>(cut.claim(), A, ids)));
        reject(input, original, List.of(new Projection<>(REFILL_TYPES, A, ids)));

        for (var open : List.of(model(MIXED, false, 0), model(INDIVISIBLE, true, 0))) {
            check(resume(open, null, WORK).evidence().claims().isEmpty(), "solvable order rejected");
            check(verifyAgainst(original, open, WORK, BYTES).coverage() == INVALID, "stale anchor");
            reject(open, original, evidence.projections());
        }
        var wider = model(INDIVISIBLE, false, 48);
        var sparse = resume(wider, null, WORK);
        check(sparse.coverage().domains().isEmpty() && sparse.evidence().claims().contains(ORIGINAL_INFEASIBLE), sparse);

        for (var example : List.of(input, model(MIXED, false, 0), model(INDIVISIBLE, true, 0)))
            live(example, example == input);
        complementary(A, C);
        complementary(C, A);
        var credit = grant(input);
        handoff(input, credit);
        var start = merge(input, credit, original, WORK, BYTES);
        check(start.evidence().claims().equals(Set.of(ORIGINAL_INFEASIBLE, REFILL_TYPES)), start);
        var complete = resume(input, start, WORK);
        check(complete.evidence().claims().equals(ALL) && complete.evidence().projections().size() == 2, complete);
        var bill = complete.evidence().projections().get(1);
        reject(input, complete, List.of(cut, new Projection<>(REFILL_PARETO, B, bill.rows())));
        for (int cap = 1; cap < 2048; cap *= 2) {
            var progress = resume(input, start, cap);
            check(progress.evidence().claims().containsAll(start.evidence().claims()), "lost count root");
        }

        check(sparse.evidence().projections().get(0).pooled(), sparse);
        var old = literal(wider);
        var joined = merge(wider, old, sparse, WORK, BYTES);
        check(joined.evidence().projections().size() == 2, joined);
        var file = Files.createTempFile("count-capture", ".cgd");
        try {
            for (var proof : List.of(old, sparse, joined, original, complete)) {
                write(file, proof);
                check(Files.readAllBytes(file)[3] == (proof == joined || proof == sparse ? '8' : '7'), "row format");
                check(proof.equals(read(file)), "projection changed in transit");
                checked(proof == original || proof == complete ? input : wider, read(file));
            }
        } finally {
            Files.deleteIfExists(file);
        }
    }
}
