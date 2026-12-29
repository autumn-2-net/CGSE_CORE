// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A producer must first spend an opening target to make a returned tool.
 * All count tests are confined to the verified word, even on a large support. */
public final class ForceProofScopeTest {
    private static GraphPlan<String> order(int length, int readers, boolean have) {
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        var word = new ArrayList<PlanStep>();
        String key = "T";
        for (int i = 0; i < length; i++) {
            String id = "a" + i;
            catalog.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1)), Map.of(id, 1L)));
            word.add(new PlanStep.Batch(id, 1));
            key = id;
        }
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        var outputs = new LinkedHashMap<String, Long>();
        var stock = new LinkedHashMap<String, Long>();
        stock.put("T", 1L);
        stock.put("ore", 3L);
        if (have) stock.put(key, 1L);
        inputs.add(new GraphRecipe.Slot<>(key, 1));
        inputs.add(new GraphRecipe.Slot<>("ore", 1));
        outputs.put(key, 1L);
        outputs.put("T", 1L);
        for (int i = 0; i < readers; i++) {
            inputs.add(new GraphRecipe.Slot<>("read" + i, 1, i, true, true));
            outputs.put("read" + i, 1L);
            stock.put("read" + i, 1L);
        }
        catalog.put("make", new GraphRecipe<>("make", "make", inputs, outputs));
        word.add(new PlanStep.Batch("make", 3));
        // An unexecuted alternative is outside the counterexample domain.
        catalog.put("free", new GraphRecipe<>("free", "free", List.of(), Map.of("T", 1L)));
        if (have) {
            // Omitting all seed firings and the third make still gains two T.
            var smaller = new GraphPlan<>("T", 3, false, new PlanStep.Batch("make", 2), catalog,
                    stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(smaller);
        }
        return new GraphPlan<>("T", 3, false, new PlanStep.Sequence(word), catalog,
                stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static void check(int length, int readers, boolean have) {
        var plan = order(length, readers, have);
        var main = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var verified = new PlanVerification<>(plan, main)) {
            while (!verified.step()) {}
            for (boolean cancel : new boolean[]{false, true}) {
                var b = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
                try (var proof = new ForceCraftProof<>(plan, verified, Map.of(), b)) {
                    try {
                        while (!CountFrontierChecks.visit(b, 2, proof::step)) {
                            if (cancel && b.reservedBytes() > 0) b.cancel();
                        }
                        if (cancel || proof.proved() == have)
                            throw new AssertionError("Wrong scope " + length + "/" + readers + "/" + proof.outcome());
                    } catch (CancellationException stop) {
                        if (!cancel || proof.proved()) throw new AssertionError("Cancelled proof escaped");
                    }
                } finally {
                    if (b.reservedBytes() != 0) throw new AssertionError("Proof workspace leaked");
                }
            }
            var extra = new LinkedHashMap<>(plan.initialExact());
            extra.put("a0", BigInteger.ONE);
            var changed = GraphPlan.ownedRefill(plan, plan.steps(), plan.recipes(), extra, Map.of(),
                    GraphPlan.Result.FEASIBLE, 0);
            for (var foreign : List.of(order(1, 0, false), changed)) {
                try (var ignored = new ForceCraftProof<>(foreign, verified, Map.of(), main)) {
                    throw new AssertionError("Foreign word or opening accepted the same verification");
                } catch (IllegalArgumentException expected) {}
            }
            var bill = GraphPlan.ownedRefill(plan, plan.steps(), plan.recipes(), plan.initialExact(),
                    Map.of("ore", BigInteger.ONE), GraphPlan.Result.MISSING_INPUT, 0);
            try (var paid = new PlanVerification<>(bill.fundedForVerification(), main)) {
                while (!paid.step()) {}
                try (var proof = new ForceCraftProof<>(bill, paid, Map.of(), main)) {
                    while (!proof.step()) {}
                    if (proof.proved() == have) throw new AssertionError("Private funded opening lost");
                }
            }
        } finally {
            if (main.reservedBytes() != 0) throw new AssertionError("Verification leaked");
        }
    }

    public static void main(String[] args) {
        for (boolean have : new boolean[]{false, true}) {
            check(101, 0, have);
            check(2, 1040, have);
        }
    }
}
