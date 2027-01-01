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
            var sparse = new HashMap<>(choices);
            sparse.values().removeIf(index -> index == 0);
            if ((proofs.sourceConflict(sparse, choices.keySet()) != null) != rejected ||
                    (proofs.sourceConflict(sparse, null) != null) != rejected ||
                    proofs.sourceConflict(sparse, Set.of("X", "Y")) != null ||
                    proofs.sourceConflict(sparse, Set.of("Z", "Y")) != null)
                throw new AssertionError("default source escaped its active domain " + choices);
            if (!rejected) {
                var graph = compiler.compile("P", choices, EXCLUDED, budget);
                var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("pair", 1),
                        new PlanStep.Batch(z == 0 ? "regular" : "via", 1),
                        new PlanStep.Batch(y == 0 ? "left" : "right", 1), new PlanStep.Batch("goal", 1)));
                PlanVerifier.verify(new GraphPlan<>("P", 1, false, word, graph.recipes(), STOCK,
                        Map.of(), Map.of(), PlanningStatus.funded(), 0, 0));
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
                        Map.of(), Map.of(), PlanningStatus.funded(), 0, 0));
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
            OrderProofs<String>.SourceLookup parked = null;
            proofs.publish(model, List.of(new CountConflict(List.of(
                    CountConflict.bound(model.recipes.indexOf(only), BigInteger.ZERO, false)))));
            for (int i = 0; i < 132; i++) {
                var choices = Map.of("P", i);
                var graph = compiler.compile("P", choices, Set.of(), budget);
                try (var explain = new SourceExplanation<>(proofs, compiler, "P", Set.of(), Set.of(), graph, choices, budget)) {
                    while (!explain.step()) {}
                    if (!choices.equals(proofs.sourceConflict(choices))) throw new AssertionError("missing " + i);
                }
                if (i == 130) {
                    parked = proofs.sourceLookup(Map.of("P", 131), null);
                    if (CountFrontierChecks.visit(budget, 1, parked::step) || parked.result() != null)
                        throw new AssertionError("source miss crossed a turn");
                }
            }
            if (proofs.sourceConflict(Map.of("P", 132)) != null) throw new AssertionError("only funded source lost");
            budget.charge(budget.remainingWork());
            budget.compilationCharge(budget.remainingCompilationWork());
            long paid = budget.threadTicks();
            lookup(parked, Map.of("P", 131), budget);
            for (int i = 0; i < 2; i++) {
                lookup(proofs.sourceLookup(Map.of("P", 132), null), null, budget);
                lookup(proofs.sourceLookup(Map.of("P", 131), Set.of()), null, budget);
                lookup(proofs.sourceLookup(Map.of("P", 131), Set.of("P")), Map.of("P", 131), budget);
            }
            if (paid != budget.threadTicks() || budget.workRejected()) throw new AssertionError("paid source match");
            var pending = proofs.sourceLookup(Map.of("P", 131), null);
            if (CountFrontierChecks.visit(budget, 1, pending::step)) throw new AssertionError("unsliced source hit");
            budget.cancel();
            try { pending.step(); throw new AssertionError("continued a cancelled source lookup"); }
            catch (CancellationException expected) {
                if (pending.result() != null) throw new AssertionError("partial core");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("source table leaked");
    }

    private static void lookup(OrderProofs<String>.SourceLookup lookup, Map<String, Integer> expected, PlanningBudget b) {
        for (int turns = 0; ; turns++) {
            long start = b.serviceTicks();
            boolean done = CountFrontierChecks.visit(b, 1, lookup::step);
            long used = b.serviceTicks() - start;
            if (used <= 0 || used > PlanningBudget.WORK_SCALE || turns > 132)
                throw new AssertionError("unbounded source match");
            if (done) break;
            if (lookup.result() != null) throw new AssertionError("matched only a prefix");
        }
        long service = b.serviceTicks();
        if (!Objects.equals(expected, lookup.result()) || !lookup.step() || b.serviceTicks() != service)
            throw new AssertionError("terminal source match");
    }

    // Enumerate all source combinations so an irrelevant choice can
    // neither trigger a rejection nor erase the only funded branch.
    private static void jump() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var need = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < 4; i++) {
            need.add(new GraphRecipe.Slot<>("u" + i, 1));
            for (String source : List.of("a", "b")) {
                stock.put(source + i, 1L);
                recipes.add(r("u" + i + source, source + i, "u" + i));
            }
        }
        need.add(new GraphRecipe.Slot<>("x", 1));
        stock.put("raw", 1L);
        recipes.add(r("bad", "absent", "x"));
        recipes.add(r("good", "raw", "x"));
        recipes.add(0, new GraphRecipe<>("finish", "finish", need, Map.of("p", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var budget = new PlanningBudget(0, 10_000_000, 256L << 20, () -> false, System::nanoTime);
        var graph = compiler.compile("p", Map.of(), Set.of(), budget);
        var model = RecipeCountModel.forProofs(compiler, "p", 1, stock, Map.of(), Set.of(), Set.of(), true, budget);
        try (var proofs = new OrderProofs<>(model, budget);
             var why = new SourceExplanation<>(proofs, compiler, "p", Set.of(), Set.of(), graph, Map.of(), budget)) {
            while (!why.step()) {}
            if (why.result() == null || proofs.rootBlocked()) throw new AssertionError("unscoped source rejection");
            for (int mask = 0; mask < 32; mask++) {
                var choices = new LinkedHashMap<String, Integer>();
                for (int i = 0; i < 4; i++) choices.put("u" + i, mask >> i & 1);
                choices.put("x", mask >> 4);
                if ((proofs.sourceConflict(choices) != null) != (mask < 16))
                    throw new AssertionError("wrong support " + choices);
            }
        }
        var answer = new GraphPlanner<>(compiler).plan("p", 1, stock, true, true, budget);
        if (!answer.status().executable() || !answer.patternTimes().containsKey("good") || answer.patternTimes().containsKey("bad"))
            throw new AssertionError("valid source lost");
        PlanVerifier.verifyRuntimeInventory(answer);
        if (budget.reservedBytes() != 0) throw new AssertionError("source storage");
    }

    private static void prefixCaps() {
        var random = new Random(2609261947L);
        for (int trial = 0; trial < 300; trial++) {
            int available = 4 + random.nextInt(25);
            var recipes = new ArrayList<GraphRecipe<String>>();
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var block = new LinkedHashMap<String, BigInteger>();
            int[] weight = new int[3];
            int cost = 0;
            for (int i = 0; i < 3; i++) {
                weight[i] = 1 + random.nextInt(5);
                recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                        List.of(new GraphRecipe.Slot<>("raw", weight[i])), Map.of("p" + i, 1L)));
                terms.put(i, BigInteger.valueOf(-weight[i]));
                int count = random.nextInt(4);
                block.put("r" + i, BigInteger.valueOf(count));
                cost += weight[i] * count;
            }
            var budget = new PlanningBudget(0, 10_000_000, 256L << 20, () -> false, System::nanoTime);
            var model = RecipeCountModel.forShell(recipes, Map.of(), Map.of("raw", (long) available), Set.of(), budget);
            try (var proofs = new OrderProofs<>(model, budget)) {
                var row = new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(-available - 1));
                proofs.publish(model, List.of(new CountConflict(List.of(row))));
                for (int a = 0; a < 5; a++) for (int b = 0; b < 5; b++) for (int c = 0; c < 5; c++) {
                    var used = Map.of("r0", BigInteger.valueOf(a), "r1", BigInteger.valueOf(b), "r2", BigInteger.valueOf(c));
                    int left = available - a * weight[0] - b * weight[1] - c * weight[2];
                    int bound = left < 0 ? 0 : cost == 0 ? 50 : Math.min(50, left / cost);
                    if (proofs.maximumAdditional(used, block, BigInteger.valueOf(50)).intValueExact() != bound)
                        throw new AssertionError("wrong prefix cap " + used + " " + block);
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("prefix storage");
        }
    }

    public static void main(String[] args) {
        jump();
        prefixCaps();
        long paid = run(WIDE, false);
        if (run(paid, false) != paid) throw new AssertionError("repeated work");
        try {
            run(paid - 1, false);
            throw new AssertionError("missed cutoff");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw stop;
        }
        try {
            run(WIDE, true);
            throw new AssertionError("missed cancellation");
        } catch (CancellationException expected) {}
        alternatives();
        System.out.println("SourceBoundaryTest work=" + paid + " supports=8 retained=132");
    }
}
