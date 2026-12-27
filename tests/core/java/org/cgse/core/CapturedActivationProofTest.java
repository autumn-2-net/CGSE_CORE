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

    public static void main(String[] args) throws IOException {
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
