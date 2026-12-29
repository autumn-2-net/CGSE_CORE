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

    private static GraphRecipe<String> operation(String name, List<String> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(name, name, inputs.stream().map(k -> new GraphRecipe.Slot<>(k, 1L)).toList(), outputs);
    }

    private static void circulation() {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        recipes.put("out", operation("out", List.of("C"), Map.of("A", 1L)));
        recipes.put("turn", operation("turn", List.of("A", "Z", "fuel"), Map.of("C", 1L, "Z", 1L, "bonus", 1L)));
        recipes.put("make", operation("make", List.of("raw", "A"), Map.of("A", 1L, "C", 1L, "Z", 1L)));
        for (long repeat : new long[]{2, 100, Long.MAX_VALUE}) {
            var stock = Map.of("C", BigInteger.valueOf(repeat), "raw", BigInteger.ONE, "fuel", BigInteger.valueOf(repeat));
            // One out/make/turn already delivers three C using the opening
            // stock. Its two gross C establish the smaller counterexample.
            var shorter = new PlanStep.Sequence(List.of(new PlanStep.Batch("out", 1), new PlanStep.Batch("make", 1),
                    new PlanStep.Batch("turn", 1)));
            PlanVerifier.verify(new GraphPlan<>("C", 3, false, shorter, recipes, stock,
                    Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
            var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("out", repeat), new PlanStep.Batch("make", 1),
                    new PlanStep.Batch("turn", repeat)));
            for (boolean infer : new boolean[]{false, true}) {
                var plan = new GraphPlan<>("C", 3, false, word, recipes, stock, infer ? Map.of("bonus", repeat) : Map.of(),
                        Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
                var main = new PlanningBudget(0, 100_000, 32L << 20, () -> false, System::nanoTime);
                try (var verified = new PlanVerification<>(plan, main)) {
                    while (!verified.step()) {}
                    boolean settled = false;
                    for (long limit : new long[]{16, 512, 16_384, 100_000, 1_000_000}) for (long bytes : new long[]{1024, 32L << 20}) {
                        var budget = new PlanningBudget(0, limit, bytes, () -> false, System::nanoTime);
                        try (var proof = new ForceCraftProof<>(plan, verified, Map.of(), budget)) {
                            try {
                                while (!proof.step()) {}
                                settled |= proof.outcome() != ForceCraftProof.Outcome.MEMORY_LIMIT;
                            } catch (PlanningBudget.Exhausted stop) {
                                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
                            }
                            if (proof.proved()) throw new AssertionError("Avoidable repeated conversions accepted");
                        }
                        if (budget.reservedBytes() != 0) throw new AssertionError("Circulation workspace leaked");
                    }
                    if (!settled) throw new AssertionError("No completed circulation check");
                }
                if (main.reservedBytes() != 0) throw new AssertionError("Circulation verification leaked");
            }
        }
    }

    public static void main(String[] args) {
        circulation();
        for (boolean have : new boolean[]{false, true}) {
            check(101, 0, have);
            check(2, 1040, have);
        }
    }
}
