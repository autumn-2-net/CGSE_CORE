// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The mandatory returned tool proves the one-type, one-unit minimum.
 * Both routes need one fee. Only the longer route also consumes stock. */
public final class ReceiptProofOrderTest {
    private static final Map<String, Long> STOCK = Map.of("tool", 1L, "raw", 1L);
    private static final Map<String, Long> MANDATORY = Map.of("tool", 1L);

    private static GraphPlan<String> receipt(GraphRecipe<String> r, boolean proven) {
        var paid = new GraphPlan<>("T", 1, true, new PlanStep.Batch(r.id(), 1), Map.of(r.id(), r),
                r.inputs(), MANDATORY, Map.of("fee", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(paid.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(paid.fundedForVerification());
        if (proven) return paid.withSeedOptimality(new GraphPlan.SeedOptimality(1, 1, true, true, true));
        return paid;
    }

    private static void inspect(GraphPlan<String> archive, boolean cheapProof, boolean keepOld) {
        if (archive.initial().containsKey("raw") || archive.alternatives().size() != (keepOld ? 1 : 0)
                || !archive.alternativesCompared() || archive.alternativesLimited())
            throw new AssertionError("Lost evidence or failed to prefer the smaller opening " + archive.initial());
        if ((archive.seedOptimality() != null) != cheapProof)
            throw new AssertionError("Moved a certificate between different words");
        if (!cheapProof && !keepOld) return;
        var proven = cheapProof ? archive : archive.alternatives().get(0);
        var claim = proven.seedOptimality();
        if (claim == null || !claim.cardinalityProven() || !claim.quantitiesParetoProven()
                || proven.initial().containsKey("raw") == cheapProof)
            throw new AssertionError("Lost certified word " + claim);
    }

    private enum Offer { KNOWN, CHECKED, IMPORT }

    public static void main(String[] args) {
        var fee = new GraphRecipe.Slot<>("fee", 1L);
        var tool = new GraphRecipe.Slot<>("tool", 1L);
        var output = Map.of("tool", 1L, "T", 1L);
        var simple = new GraphRecipe<>("simple", "simple", List.of(fee, tool), output);
        var extra = new GraphRecipe<>("extra", "extra", List.of(fee, tool, new GraphRecipe.Slot<>("raw", 1L)), output);
        var compiler = new GraphCompiler<>(List.of(simple, extra));
        for (var offer : Offer.values()) for (boolean reverse : List.of(true, false)) {
            boolean known = offer == Offer.KNOWN;
            var old = receipt(extra, true);
            var cheaper = receipt(simple, false);
            var b = new PlanningBudget(0, 4096, 1L << 20, () -> false, System::nanoTime);
            // An imported request is repriced against the new domain. Even
            // if the invoice happens to match, its old proof must be dropped.
            var request = offer == Offer.IMPORT ? old : receipt(extra, false);
            try (var book = new PaymentBook<>(compiler, request, STOCK, Set.of(), MANDATORY, Set.of(), true, k -> false, b)) {
                book.offer(reverse ? cheaper : old, known);
                while (book.busy()) book.step();
                book.offer(reverse ? old : cheaper, known);
                while (book.busy()) book.step();
                inspect(book.result(), false, offer != Offer.IMPORT);
                // When the cheaper word has its own proof, it dominates both.
                book.offer(receipt(simple, true), known);
                while (book.busy()) book.step();
                inspect(book.result(), true, false);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Receipt storage leaked");
        }
    }
}
