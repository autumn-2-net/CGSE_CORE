// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.cgse.core.CapturedProof.*;
import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A partially admitted stock index is never evidence of a closed model. */
public final class CapturedOpeningProofTest {
    private static final int WORK = 50_000, RAM = 8 << 20;

    private static void check(boolean ok, Object why) {
        if (!ok) throw new AssertionError(why);
    }

    private static Candidate<String> material(String key) {
        return new Candidate<>(new Amount<>(new String(key), 1), null, false);
    }

    private static CapturedCatalog.Entry<String> row(String name, Input<String> input, boolean partial) {
        var recipe = new CapturedRecipe<>(List.of(input), List.of(new Amount<>("T", 1)), true, partial);
        return new CapturedCatalog.Entry<>(name, name, recipe);
    }

    private static void verify(List<CapturedCatalog.Entry<String>> recipes, Map<String, Long> stock,
                               Set<String> external, boolean force, int memory, boolean blocked) {
        var b = new PlanningBudget(0, WORK, WORK, 8192, memory, () -> false, System::nanoTime);
        var order = new CapturedBounds.Order<>("T", 1, stock, external, Map.of(), force);
        var empty = new GraphPlan<>("T", 1, false, new PlanStep.Sequence(List.of()), Map.of(), Map.of(), Map.of(),
                Map.of(), PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE), 0, 0);
        try (var proof = new CapturedCertification<>(recipes, order, empty, b)) {
            while (!proof.step()) check(proof.paid().claims().isEmpty(), "partial stock proof");
            var facts = proof.paid();
            check(facts.has(Claim.ORIGINAL_INFEASIBLE) == blocked, List.of(facts, stock, external, memory));
            if (blocked) {
                var export = capture(recipes, true, "T", 1, stock, external, Map.of(), false, force,
                        GraphMode.FULL, null, facts, WORK, RAM);
                var subject = new CapturedCatalog<>(recipes).begin("T", 1, stock, external, Map.of(), false, force, b);
                try (subject) {
                    var detached = verifyAgainst(export, subject.proofTarget(WORK, RAM), WORK, RAM);
                    check(detached.evidence() == VERIFIED && detached.checked().equals(Set.of(Claim.ORIGINAL_INFEASIBLE)),
                            detached);
                }
            }
        }
        check(b.reservedBytes() == 0, "stock proof leaked");
    }

    private static void corners(List<CapturedCatalog.Entry<String>> recipes) {
        var budget = new PlanningBudget(0, WORK, RAM, () -> false, System::nanoTime);
        var order = new CapturedBounds.Order<>("T", 3, Map.of("A", 1L), Set.<String>of(), Map.<String, Long>of(), true);
        try (var proof = new CapturedCertification<>(recipes, order, null, budget)) {
            check(!proof.excludes(Map.of()), "no conclusion before indexing");
            while (!proof.step()) budget.checkpoint();
            var evidence = proof.paid();
            check(evidence.has(Claim.ORIGINAL_INFEASIBLE), evidence);
            // One unit of either A or B fires its own recipe once. The
            // independent total is exact, including purchases split over both.
            for (int a = 0; a <= 3; a++) for (int b = 0; b <= 3; b++) {
                var caps = Map.of(new String("A"), java.math.BigInteger.valueOf(a),
                        new String("B"), java.math.BigInteger.valueOf(b));
                check(proof.excludes(caps) == (1 + a + b < 3), caps);
                check(proof.paid().equals(evidence), "a corner changed the full-order proof");
            }
        }
        check(budget.reservedBytes() == 0, "corner check leaked");
    }

    public static void main(String[] args) {
        var first = row("first", new Input<>(1, List.of(material("A"))), false);
        var second = row("second", new Input<>(1, List.of(material("B"))), false);
        var hidden = row("omitted", new Input<>(1, List.of(material("B"))), true);
        corners(List.of(first, second));
        corners(List.of(second, first));
        // Refuse the index either before or after retaining the first producer.
        for (int bytes : new int[]{1600, 4200}) {
            verify(List.of(first, second), Map.of(), Set.of(), true, bytes, true);
            verify(List.of(first, second), Map.of("B", 1L), Set.of(), true, bytes, false);
            verify(List.of(second, first), Map.of("B", 1L), Set.of(), true, bytes, false);
            verify(List.of(first, second), Map.of(), Set.of("B"), true, bytes, false);
            verify(List.of(first, second), Map.of("T", 1L), Set.of(), false, bytes, false);
            verify(List.of(first, hidden), Map.of(), Set.of(), true, bytes, false);
        }
        var stock = Map.of("A", 1L, "B", 1L);
        for (var mode : List.of(InputMode.MIXED, InputMode.INDIVISIBLE)) {
            var choice = row("lot", new Input<>(2, List.of(material("A"), material("B")), mode), false);
            verify(List.of(choice), stock, Set.of(), true, 1600, mode == InputMode.INDIVISIBLE);
        }
    }
}
