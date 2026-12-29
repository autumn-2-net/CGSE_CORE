// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

public final class SourceBoundaryTest {
    private static final int WIDE = 1_000_000;
    private static final Set<String> EXCLUDED = Set.of("skip");
    private static final Map<String, Long> STOCK = Map.of("ore", 1L, "feed", 1L, "F", 1L, "G", 1L);

    private static GraphRecipe<String> r(String id, String input, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), Map.of(output, 1L));
    }

    private static List<GraphRecipe<String>> recipes() {
        return List.of(new GraphRecipe<>("goal", "goal", List.of(new GraphRecipe.Slot<>("X", 1),
                        new GraphRecipe.Slot<>("Y", 1), new GraphRecipe.Slot<>("Z", 1)), Map.of("P", 1L)),
                r("skip", "ore", "X"), r("bad", "absent", "X"), r("regular", "feed", "Z"),
                r("via", "H", "Z"), r("left", "F", "Y"), r("right", "G", "Y"),
                new GraphRecipe<>("pair", "pair", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("X", 1L, "H", 1L)));
    }

    // The second Z producer can pay X even if its selected producer is
    // unusable. A support certificate must also restrict this indirect path.
    private static void checkSupport(OrderProofs<String> proofs, GraphCompiler<String> compiler, PlanningBudget budget) {
        for (int x = 0; x <= 1; x++) for (int z = 0; z <= 1; z++) for (int y = 0; y <= 1; y++) {
            var choices = Map.of("X", x, "Z", z, "Y", y);
            boolean rejected = proofs.sourceConflict(choices) != null;
            if (rejected != (x == 0 && z == 0)) throw new AssertionError("wrong support " + choices);
            if (!rejected) {
                var graph = compiler.compile("P", choices, EXCLUDED, budget);
                var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("pair", 1),
                        new PlanStep.Batch(z == 0 ? "regular" : "via", 1),
                        new PlanStep.Batch(y == 0 ? "left" : "right", 1), new PlanStep.Batch("goal", 1)));
                PlanVerifier.verify(new GraphPlan<>("P", 1, false, word, graph.recipes(), STOCK,
                        Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
            }
        }
    }

    private static long run(long cap, boolean cancel) {
        var budget = new PlanningBudget(0, cap, WIDE, 0, 16L << 20, () -> false, () -> 1L);
        var compiler = new GraphCompiler<>(recipes());
        var model = RecipeCountModel.forProofs(compiler, "P", 1, STOCK, Map.of(), Set.of(), EXCLUDED, false, budget);
        var graph = compiler.compile("P", Map.of(), EXCLUDED, budget);
        try (var proofs = new OrderProofs<>(model, budget);
             var explanation = new SourceExplanation<>(proofs, compiler, "P", Set.of(), EXCLUDED, graph, Map.of(), budget)) {
            if (cancel) {
                do {
                    if (explanation.step()) throw new AssertionError("missed conditional publication");
                } while (proofs.forModel(model).isEmpty());
                budget.cancel();
            }
            try {
                if (cap == WIDE) {
                    while (!explanation.step()) {}
                } else if (CountFrontierChecks.finish(budget, 1, explanation::step) == 0) throw new AssertionError();
            } catch (CancellationException | PlanningBudget.Exhausted stop) {
                if (explanation.result() != null || proofs.forModel(model).isEmpty() || proofs.rootBlocked())
                    throw new AssertionError("incomplete relaxation discarded or enlarged the prior clause");
                throw stop;
            }
            if (!Map.of("X", 0, "Z", 0).equals(explanation.result()) || proofs.rootBlocked())
                throw new AssertionError("source boundary " + explanation.result());
            long paid = budget.searchWork();
            if (cap == WIDE) {
                checkSupport(proofs, compiler, budget);
                var reordered = new ArrayList<>(recipes());
                Collections.reverse(reordered);
                var view = new GraphCompiler<>(reordered, compiler.mode(), compiler.verificationCatalog());
                try (var foreign = new SourceExplanation<>(proofs, view, "P", Set.of(), EXCLUDED,
                        view.compile("P", Map.of(), EXCLUDED, budget), Map.of(), budget)) {
                    while (!foreign.step()) {}
                    if (foreign.result() != null) throw new AssertionError("ordinal escaped to reordered catalog");
                }
                var open = compiler.compile("P", Map.of(), Set.of(), budget);
                var paidWord = new PlanStep.Sequence(List.of(new PlanStep.Batch("skip", 1),
                        new PlanStep.Batch("regular", 1), new PlanStep.Batch("left", 1), new PlanStep.Batch("goal", 1)));
                PlanVerifier.verify(new GraphPlan<>("P", 1, false, paidWord, open.recipes(), STOCK,
                        Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
                try (var available = new SourceExplanation<>(proofs, compiler, "P", Set.of(), Set.of(), open, Map.of(), budget);
                     var extra = new SourceExplanation<>(proofs, compiler, "P", Set.of("Y"), EXCLUDED, graph, Map.of(), budget)) {
                    while (!available.step()) {}
                    while (!extra.step()) {}
                    if (available.result() != null || extra.result() != null) throw new AssertionError(
                            "source domain, exclusions removed=" + available.result() + ", extra goal=" + extra.result());
                }
            }
            return paid;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("source memory leaked");
        }
    }

    private static void alternatives() {
        var budget = new PlanningBudget(0, WIDE, () -> false);
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 132; i++) recipes.add(r("denied" + i, "absent", "P"));
        var only = r("only", "ore", "P");
        recipes.add(only);
        var compiler = new GraphCompiler<>(recipes);
        var model = RecipeCountModel.forProofs(compiler, "P", 1, STOCK, Map.of(), Set.of(), Set.of(), false, budget);
        try (var proofs = new OrderProofs<>(model, budget)) {
            proofs.publish(model, List.of(new CountConflict(List.of(
                    CountConflict.bound(model.recipes.indexOf(only), BigInteger.ZERO, false)))));
            for (int i = 0; i < 132; i++) {
                var choices = Map.of("P", i);
                var graph = compiler.compile("P", choices, Set.of(), budget);
                try (var explain = new SourceExplanation<>(proofs, compiler, "P", Set.of(), Set.of(), graph, choices, budget)) {
                    while (!explain.step()) {}
                    if (!choices.equals(proofs.sourceConflict(choices))) throw new AssertionError("missing " + i);
                }
            }
            if (proofs.sourceConflict(Map.of("P", 132)) != null) throw new AssertionError("only funded source lost");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("source table leaked");
    }

    public static void main(String[] args) {
        long paid = run(WIDE, false);
        if (run(paid, false) != paid) throw new AssertionError("repeated work");
        try {
            run(paid - 1, false);
            throw new AssertionError("missed cutoff");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
        }
        try {
            run(WIDE, true);
            throw new AssertionError("missed cancellation");
        } catch (CancellationException expected) {}
        alternatives();
        System.out.println("SourceBoundaryTest work=" + paid + " supports=8 retained=132");
    }
}
