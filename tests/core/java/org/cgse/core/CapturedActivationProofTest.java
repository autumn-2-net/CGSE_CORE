// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.io.IOException;
import java.math.BigInteger;
import java.nio.file.Files;
import java.util.*;
import static java.math.BigInteger.*;
import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Closed stock conflict, incremental publication, funding and portable evidence on the same order. */
public final class CapturedActivationProofTest {
    private static final long WORK = 1_000_000, BYTES = 8L << 20;
    private static final Map<String, Long> STOCK = Map.of("A", 1L, "B", 1L, "C", 2L, "D", 2L);
    private static Input<String> pick(long cost, String... options) {
        return new Input<>(1, Arrays.stream(options).map(k ->
                new Candidate<>(new Amount<>(k, cost), null, false)).toList(), InputMode.MIXED);
    }

    private static CapturedCatalog.Entry<String> rule(String id, String out, int quantity, List<Input<String>> inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                List.of(new Amount<>(out, quantity)), true, false));
    }

    private static CapturedCatalog<String> model() {
        return new CapturedCatalog<>(List.of(
            rule("grow", "A", 5, List.of(pick(4, "A"))),
            rule("fill", "A", 1, List.of(pick(1, "B", "C"))),
            rule("assembly", "T", 1, List.of(pick(1, "A"), pick(1, "C", "D"))),
            rule("supply", "C", 1, List.of(pick(1, "raw")))));
    }

    private static void check(boolean pass, Object info) {
        if (!pass) throw new AssertionError(info);
    }

    // Independent consumers may retain snapshots without holding the
    // continuation or the search's account. Replay every visible version,
    // during the next steps and again after releasing all search state.
    private static void replayVersion(PlanningSnapshot<String> event, Target input) {
        if (event.originalInfeasible()) {
            var receipt = event.originalReceipt();
            check(receipt != null, event);
            var claim = receipt.certificate(WORK, BYTES);
            check(claim.witness() == null && claim.evidence().conditional() == null &&
                    claim.coverage().domains().isEmpty(), "inventory proof needs physical rows");
            var stock = verifyAgainst(claim, input, WORK, BYTES);
            check(stock.anchored() && stock.checked().equals(Set.of(ORIGINAL_INFEASIBLE)), stock);
        }
        if (event.plan() == null) return;
        var receipt = event.receipt();
        check(receipt != null, event);
        try {
            receipt.certificate(1, BYTES);
            throw new AssertionError("export work ignored");
        } catch (CapturedProof.Limit stopped) { /* retry the same frozen revision */ }
        try {
            receipt.certificate(WORK, 1);
            throw new AssertionError("export memory ignored");
        } catch (CapturedProof.Limit stopped) { /* no search charge */ }
        var proof = receipt.certificate(WORK, BYTES);
        var verified = verifyAgainst(proof, input, WORK, BYTES);
        check(verified.anchored() && verified.evidence() == VERIFIED && verified.checked().equals(receipt.claims())
                && verified.conditional() == VERIFIED && verified.execution() == INCOMPLETE, verified);
        check(event.plan().missingExact().values().stream().sorted().toList()
                .equals(proof.evidence().bill().values().stream().sorted().toList()), proof);
    }

    // Attach seed evidence to an invoice discovered after a stock cut.
    // Compare explicit final stock, catalyst return and no seed. Paying
    // raw units and reserving a returned starter are distinct obligations.
    private static void attachedBounds() {
        for (boolean grow : List.of(false, true)) for (boolean returns : List.of(false, true)) {
            var budget = new PlanningBudget(0, WORK, WORK, 8192, BYTES, () -> false, System::nanoTime);
            var entries = new ArrayList<CapturedCatalog.Entry<String>>();
            var inputs = new ArrayList<Input<String>>();
            var outputs = new ArrayList<Amount<String>>();
            var required = new HashMap<String, Long>();
            var initial = new HashMap<>(STOCK);
            if (grow) {
                entries.add(rule("grow", "A", 5, List.of(pick(4, "A"))));
                entries.add(rule("fill", "A", 1, List.of(pick(1, "B", "C"))));
                inputs.add(pick(1, "A"));
                inputs.add(pick(1, "C", "D"));
            } else {
                inputs.add(pick(1, "A", "B", "C"));
                inputs.add(pick(1, "B", "C", "D"));
            }
            if (returns || grow) initial.put("X", 1L);
            if (returns) {
                inputs.add(pick(1, "X"));
                outputs.add(new Amount<>("X", 1));
            } else if (grow) required.put("X", 1L);
            outputs.add(new Amount<>("T", 1));
            entries.add(new CapturedCatalog.Entry<>("assembly", "assembly",
                    new CapturedRecipe<>(inputs, outputs, true, false)));
            entries.add(rule("supply", "C", 1, List.of(pick(1, "raw"))));
            var work = new CapturedCatalog<>(entries).begin("T", 4, initial, Set.of(), required, true, true, budget);
            var plan = PlanRetention.solve(work, budget).plan();
            var evidence = work.certificate(WORK, BYTES);
            var replay = verifyAgainst(evidence, work.proofTarget(WORK, BYTES), WORK, BYTES);
            check(replay.anchored() && replay.evidence() == VERIFIED && replay.conditional() == VERIFIED, replay);
            check(replay.checked().containsAll(Set.of(ORIGINAL_INFEASIBLE, REFILL_PARETO, SEED_TYPES, SEED_PARETO)), replay);
            check(plan.seeds().equals(grow || returns ? Map.of("X", 1L) : Map.of()), plan.seeds());
            check(plan.missingExact().values().stream().reduce(ZERO, BigInteger::add).equals(TWO), plan.missingExact());
            check(budget.reservedBytes() == 0, "seed evidence leak");
        }
    }

    private static void frozen() throws Exception {
        var worker = java.util.concurrent.Executors.newSingleThreadExecutor();
        try {
            var budget = new PlanningBudget(0, WORK, WORK, 8192, BYTES, () -> false, System::nanoTime);
            var work = model().begin("T", 4, STOCK, false, true, budget);
            var input = work.proofTarget(WORK, BYTES);
            var history = new ArrayList<PlanningSnapshot<String>>();
            var checks = new ArrayList<java.util.concurrent.Future<?>>();
            try (work) {
                long previous = 0;
                boolean done;
                do {
                    done = work.step();
                    var event = work.latest();
                    if (event.revision() == previous) continue;
                    check(event.revision() > previous, event);
                    previous = event.revision();
                    history.add(event);
                    checks.add(worker.submit(() -> replayVersion(event, input)));
                } while (!done);
            }
            long ticks = budget.serviceTicks();
            for (var future : checks) future.get(10, java.util.concurrent.TimeUnit.SECONDS);
            check(history.stream().anyMatch(p -> p.plan() == null && p.originalInfeasible()), history);
            check(history.stream().anyMatch(p -> p.plan() != null && p.receipt().claims().contains(REFILL_PARETO)), history);
            for (var event : history) replayVersion(event, input);
            check(budget.serviceTicks() == ticks && budget.reservedBytes() == 0, "replay billed to search");
        } finally { worker.shutdownNow(); }
    }

    public static void main(String[] args) throws Exception {
        frozen();
        attachedBounds();
        // Need three fills before the first growth (or before the fourth
        // delivery without growth), and four withdrawals of C/D. Stock
        // supplies five exclusive or shared tokens. No individual slot short.
        for (var limit : List.of(PlanningBudget.Limit.SEARCH_LIMIT, PlanningBudget.Limit.MEMORY_LIMIT)) {
            observe(limit, false);
            observe(limit, true);
        }
        observe(null, false);
    }

    private static void observe(PlanningBudget.Limit stop, boolean funded) throws IOException {
        var budget = new PlanningBudget(0, WORK, WORK, 8192, BYTES, () -> false, System::nanoTime, true);
        try (var work = model().begin("T", 4, STOCK, false, true, budget)) {
            var target = work.proofTarget(WORK, BYTES);
            while (!work.latest().originalInfeasible()) check(!work.step(), budget.diagnostics());
            var early = work.certificate(WORK, BYTES);
            var replay = verifyAgainst(early, target, WORK, BYTES);
            check(replay.anchored() && replay.evidence() == VERIFIED && replay.checked().equals(Set.of(ORIGINAL_INFEASIBLE))
                    && !replay.witnessPresent() && early.evidence().conditional() == null, replay);
            check(early.evidence().valuations().stream().anyMatch(p -> !p.activation().isEmpty()), early);
            if (stop != null) {
                if (funded) while (work.latest().plan() == null) check(!work.step(), budget.diagnostics());
                var cut = work.limited(new PlanningBudget.Exhausted(stop)).plan();
                check(cut.result() == (funded ? GraphPlan.Result.MISSING_INPUT : GraphPlan.Result.INFEASIBLE),
                        stop + " / " + cut.result());
                check(cut.missingExact().isEmpty() != funded, cut.missingExact());
                NextBindingSessionTest.evidence(work, GraphMode.FULL, true, false);
                return;
            }
            while (!work.step()) {}
            NextBindingSessionTest.evidence(work, GraphMode.FULL, true, true);
            var proof = work.certificate(WORK, BYTES);
            var e = proof.evidence();
            check(e.bill().size() == 1 && e.bill().containsValue(TWO) && e.claims().contains(REFILL_TYPES), e);
            check(!proof.coverage().complete(), "expected symbolic proof");
            var file = Files.createTempFile("cgse-activation-", ".bin");
            try {
                write(file, proof);
                var disk = read(file);
                check(disk.equals(proof) && verifyAgainst(disk, target, WORK, BYTES).checked().equals(e.claims()), disk);
                var shortRead = verifyAgainst(disk, target, 1, BYTES);
                check(!shortRead.anchored() && shortRead.checked().isEmpty(), shortRead);
            } finally { Files.deleteIfExists(file); }

            // The value of a gated output cannot be pledged as a startup credit.
            var forged = new Valuation(Map.of(), ZERO, Map.of(target.request().target(), ONE));
            var edited = new Certificate(proof.snapshot(), proof.request(), proof.coverage(), null,
                    new Evidence(GraphMode.FULL, e.conditional(), e.bill(), e.claims(), List.of(forged)));
            var invalid = verifyAgainst(edited, target, WORK, BYTES);
            check(invalid.evidence() == INVALID && invalid.conditional() == VERIFIED
                    && invalid.checked().isEmpty(), invalid);

            // Add an omitted free source. Verification against the actual
            // order must reject the stale dictionary. Replacing the stored
            // snapshot too cannot make the old inequality true.
            var rows = new ArrayList<>(proof.snapshot().patterns());
            int a = rows.stream().filter(r -> r.id().equals("grow")).findFirst().orElseThrow().outputs().get(0).what();
            rows.add(new Pattern("free", "free", List.of(), List.of(new Amount<>(a, 10)), true, true));
            var extended = new Snapshot(proof.snapshot().resources(), rows, true);
            var enlarged = new Target(extended, target.request(), GraphMode.FULL);
            check(!verifyAgainst(proof, enlarged, WORK, BYTES).anchored(), "omission");
            var changed = verifyAgainst(new Certificate(extended, proof.request(), proof.coverage(), null, e),
                    enlarged, WORK, BYTES);
            check(changed.anchored() && changed.checked().isEmpty() && changed.evidence() == INVALID, changed);
        } finally { check(budget.reservedBytes() == 0, budget.reservedBytes()); }
    }
}
