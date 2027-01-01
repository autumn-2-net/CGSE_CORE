// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import static org.cgse.core.CapturedProof.Claim.*;
import static org.cgse.core.CapturedRecipe.*;

/** The same FULL one-item order has the same proven seed cost inside a two-item request. */
public final class CapturedReducedSeedTest {
    private static final long WORK = 4_000_000, MEMORY = 64L << 20;
    private static final Map<String, Long> STOCK = Map.of("X", 1L, "A", 1L);

    private static Input<String> choose(String... keys) {
        var choices = Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, 1), null, false)).toList();
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog<String> catalog() {
        var p = new CapturedRecipe<>(List.of(choose("A"), choose("X", "Y")),
                List.of(new Amount<>("A", 1), new Amount<>("T", 1)), true, false);
        return new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("loop", "binding-loop", p)), true);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, MEMORY, () -> false, System::nanoTime);
    }

    private static GraphPlan<String> one() {
        try (var child = catalog().begin("T", 1, STOCK, true, true, budget())
                .catalysts(CatalystPolicy.MINIMAL).conditionalPreviews(true)) {
            var expected = child.proofTarget(WORK, MEMORY);
            while (!child.step()) {}
            var plan = child.result().plan();
            var proof = child.certificate(WORK, MEMORY);
            var replay = CapturedProof.verifyAgainst(proof, expected, WORK, MEMORY);
            if (child.coverage().complete() || !plan.status().executable() || !replay.anchored() ||
                    replay.execution() != CountProof.Verdict.VERIFIED ||
                    !replay.checked().containsAll(Set.of(SEED_TYPES, SEED_PARETO)) || plan.seedOptimality() == null)
                throw new AssertionError("Expected independently proved symbolic seed bounds " + replay);
            return plan;
        }
    }

    public static void main(String[] args) {
        var paid = one();
        var b = budget();
        var request = new RequestPlanningWork<String>(null, catalog(), "T", 2, STOCK, Set.of(), null,
                true, true, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, false, false, b, () -> false, r -> {});
        try {
            while (!request.advance(null)) {}
            var selected = request.result();
            if (!selected.status().executable() || selected.amount() != 1 || !selected.seeds().equals(paid.seeds()) ||
                    !selected.initialExact().equals(paid.initialExact()) || !selected.recipes().equals(paid.recipes()) ||
                    !selected.steps().equals(paid.steps())) throw new AssertionError("Unexpected selected word " + b.diagnostics());
            PlanVerifier.verify(selected);
            if (request.latest().plan() != selected ||
                    selected.status().plan() != PlanningStatus.Plan.FUNDED)
                throw new AssertionError("Quantity claim escaped");
            var snapshot = request.latest();
            var original = snapshot.originalReceipt();
            var smaller = snapshot.receipt();
            if (!snapshot.status().originalInfeasible() || original == null || smaller == null ||
                    original.amount() != 2 || smaller.amount() != 1) throw new AssertionError(snapshot);
            var two = original.certificate(WORK, MEMORY);
            var single = smaller.certificate(WORK, MEMORY);
            try (var a = catalog().begin("T", 2, STOCK, true, true, budget());
                 var b1 = catalog().begin("T", 1, STOCK, true, true, budget())) {
                var order = a.proofTarget(WORK, MEMORY);
                var reduced = b1.proofTarget(WORK, MEMORY);
                var debit = CapturedProof.verifyAgainst(two, order, WORK, MEMORY);
                var credit = CapturedProof.verifyAgainst(single, reduced, WORK, MEMORY);
                if (!debit.anchored() || !debit.checked().equals(Set.of(ORIGINAL_INFEASIBLE)) ||
                        !credit.anchored() || !credit.checked().equals(Set.of(SEED_TYPES, SEED_PARETO)) ||
                        credit.execution() != CountProof.Verdict.VERIFIED ||
                        CapturedProof.verifyAgainst(two, reduced, WORK, MEMORY).anchored() ||
                        CapturedProof.verifyAgainst(single, order, WORK, MEMORY).anchored())
                    throw new AssertionError("wrong receipt scope " + debit + " " + credit);
            }
            if (!paid.seedOptimality().equals(selected.seedOptimality()))
                throw new AssertionError("One-item seed evidence lost " + paid.seedOptimality() + " -> " + selected.seedOptimality());
        } finally { request.close(); }
    }
}
