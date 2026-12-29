// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Multi-recipe turnover is a property of the word, not one recipe's ports. */
public final class RefillCycleStructureTest {
    private static int checks;
    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return MissingMaterialExpansionTest.recipe(id, in, out);
    }
    private record Fixture(List<GraphRecipe<String>> recipes, PlanStep body, PlanStep word) {}
    private static Fixture cycle(int length, long startup, long gain, long demand, long coproduct, long runs) {
        var recipes = new ArrayList<GraphRecipe<String>>(); var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < length; i++) {
            String input = i == 0 ? "A" : "middle" + i;
            var in = new LinkedHashMap<String, Long>(); in.put(input, i == 0 ? startup : (long) i + 1);
            if (i == 0) in.put("feed", 1L);
            var out = new LinkedHashMap<String, Long>(); out.put(i == length - 1 ? "A" : "middle" + (i + 1), i == length - 1 ? startup + gain : (long) i + 2);
            if (i == length - 1 && coproduct > 0) out.put("joint", 1L);
            recipes.add(r("r" + i, in, out)); steps.add(new PlanStep.Batch("r" + i, 1));
        }
        var in = new LinkedHashMap<String, Long>(); in.put("A", demand); if (coproduct > 0) in.put("joint", coproduct);
        recipes.add(r("finish", in, Map.of("G", 1L)));
        PlanStep body = new PlanStep.Sequence(steps);
        return new Fixture(recipes, body, new PlanStep.Sequence(List.of(new PlanStep.Repeat(body, runs), new PlanStep.Batch("finish", 1))));
    }
    public static void main(String[] args) throws Exception {
        variants(); shapes(); ordinaryAndBounded();
        RefillWordPruningTest.lifecycle(wide(128), Map.of());
        System.out.println("RefillCycleStructureTest: assertions=" + checks);
    }
    private static void variants() {
        for (int length : new int[] {2, 3, 5}) for (long startup : new long[] {1, 3, 9}) for (long gain : new long[] {1, 2, 4})
            for (long seed : new long[] {0, startup}) for (long joint : new long[] {0, 12}) {
                long demand = startup + 4 * gain;
                long needed = Math.max((demand + seed - startup + gain - 1) / gain, joint);
                var fixture = cycle(length, startup, gain, demand, joint, needed + 7);
                check(fixture.recipes.stream().noneMatch(GraphRecipe::hasInputReturns), "Fixture has a direct self return");
                for (long feed : new long[] {0, needed - 1, needed}) {
                    var recipes = new ArrayList<>(fixture.recipes); Collections.reverse(recipes);
                    var stock = Map.of("feed", feed); var seeds = seed == 0 ? Map.<String, Long>of() : Map.of("A", seed);
                    var original = RefillWordPruningTest.literalPlan(recipes, fixture.word, seeds, stock, Set.of());
                    var result = prune(original, stock);
                    check(result.patternTimesExact().get("r0").equals(BigInteger.valueOf(needed)), "Multi-step count " + result.patternTimesExact());
                    check(result.initialExact().get("feed").equals(BigInteger.valueOf(needed)), "Multi-step feed quantity");
                    for (int i = 0; i < length; i++) check(result.patternTimesExact().get("r" + i).equals(BigInteger.valueOf(needed)), "Reordered or split a cycle body");
                    var b = MissingMaterialExpansionTest.budget(100_000);
                    try (var expansion = new MissingMaterialExpansion<>(new GraphCompiler<>(recipes), original, stock, Set.of(), Set.of(), true, false, b)) {
                        while (!expansion.step()) {}
                        check(expansion.result().missingExact().equals(result.missingExact()), "Completed expansion did not refine the loop");
                    }
                    check(b.reservedBytes() == 0, "Expansion lifecycle");
                }
            }
    }
    private static void shapes() {
        var fixture = cycle(2, 1, 1, 10, 0, 20);
        var parts = new ArrayList<PlanStep>(); for (int i = 0; i < 20; i++) parts.add(fixture.body); parts.add(new PlanStep.Batch("finish", 1));
        var old = RefillWordPruningTest.literalPlan(fixture.recipes, new PlanStep.Sequence(parts), Map.of(), Map.of(), Set.of());
        var flat = prune(old, Map.of());
        // The original per-batch result keeps ten pairs. Exact adjacent block
        // recognition can then prune a whole pair, matching a composite repeat.
        check(flat.patternTimesExact().get("r0").equals(BigInteger.valueOf(9)) && flat.initialExact().get("feed").equals(BigInteger.valueOf(9)),
                "Flat shared occurrences were skipped: " + flat.patternTimesExact() + "/" + flat.initialExact());
        PlanStep deep = fixture.word; for (int i = 0; i < 200; i++) deep = new PlanStep.Sequence(List.of(deep));
        old = RefillWordPruningTest.literalPlan(fixture.recipes, deep, Map.of(), Map.of(), Set.of());
        check(prune(old, Map.of()).patternTimesExact().get("r0").equals(BigInteger.valueOf(9)), "Deep structural scan failed");
        var huge = BigInteger.valueOf(Long.MAX_VALUE).pow(2);
        PlanStep repeated = new PlanStep.Repeat(new PlanStep.Repeat(fixture.body, Long.MAX_VALUE), Long.MAX_VALUE);
        var initial = Map.of("A", BigInteger.ONE, "feed", huge);
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>(); fixture.recipes.forEach(r -> bindings.put(r.id(), r));
        var large = new GraphPlan<>("G", 1, false, new PlanStep.Sequence(List.of(repeated, new PlanStep.Batch("finish", 1))), bindings,
                initial, Map.of(), initial, GraphPlan.Result.MISSING_INPUT, 0, 0);
        check(prune(large, Map.of()).patternTimesExact().get("r0").equals(BigInteger.valueOf(9)), "Huge repeat was expanded or clipped");
        var zeroWord = new PlanStep.Sequence(List.of(new PlanStep.Repeat(fixture.body, 0), new PlanStep.Batch("r0", 0), new PlanStep.Batch("finish", 1)));
        old = RefillWordPruningTest.literalPlan(fixture.recipes, zeroWord, Map.of(), Map.of(), Set.of());
        check(prune(old, Map.of()) == old, "Zero-count cycles triggered refinement");
    }
    private static void ordinaryAndBounded() {
        var recipes = new ArrayList<GraphRecipe<String>>(); var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < 64; i++) {
            recipes.add(r("r" + i, Map.of(i == 0 ? "raw" : "k" + i, 1L), Map.of(i == 63 ? "G" : "k" + (i + 1), 1L)));
            steps.add(new PlanStep.Batch("r" + i, 1));
        }
        Collections.reverse(recipes);
        var old = RefillWordPruningTest.literalPlan(recipes, new PlanStep.Sequence(steps), Map.of(), Map.of(), Set.of());
        var b = MissingMaterialExpansionTest.budget(100_000);
        try (var pruning = new RefillWordPruning<>(old, Map.of(), Set.of(), true, false, b)) {
            while (!pruning.step()) {}
            check(pruning.result() == old, "Catalog order masqueraded as word turnover");
        }
        check(b.reservedBytes() == 0, "Ordinary scan workspace");
        var wide = wide(4096); b = MissingMaterialExpansionTest.budget(1_000_000);
        try (var pruning = new RefillWordPruning<>(wide, Map.of(), Set.of(), true, false, b)) {
            while (!pruning.step()) {}
            check(pruning.result().patternTimesExact().get("make").equals(BigInteger.valueOf(9)), "Missed wide turnover");
        }
        check(b.reservedBytes() == 0, "Structural cutoff workspace");
        var fixture = cycle(2, 1, 1, 10, 0, 20);
        old = RefillWordPruningTest.literalPlan(fixture.recipes, fixture.word, Map.of(), Map.of(), Set.of());
        for (long limit : new long[]{1, 32, 64, 128}) {
            b = MissingMaterialExpansionTest.budget(limit);
            try (var pruning = new RefillWordPruning<>(old, Map.of(), Set.of(), true, false, b)) {
                try { while (!pruning.step()) {} check(b.searchWork() <= limit, "Exceeded request limit"); }
                catch (PlanningBudget.Exhausted e) { check(e.limit() == PlanningBudget.Limit.SEARCH_LIMIT && pruning.result() == old, "Wrong cutoff"); }
                RefillWordPruningTest.literalVerify(pruning.result(), Map.of(), Set.of());
            }
            check(b.reservedBytes() == 0, "Interrupted structural scan");
        }
    }
    private static GraphPlan<String> wide(int size) {
        var in = new LinkedHashMap<String, Long>(); in.put("A", 1L);
        var out = new LinkedHashMap<String, Long>(); out.put("B", 1L);
        for (int i = 0; i < size; i++) { in.put("feed" + i, 1L); out.put("waste" + i, 1L); }
        var recipes = List.of(r("make", in, out), r("return", Map.of("B", 1L), Map.of("A", 2L)), r("finish", Map.of("A", 10L), Map.of("G", 1L)));
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("make", 1), new PlanStep.Batch("return", 1)));
        return RefillWordPruningTest.literalPlan(recipes, new PlanStep.Sequence(List.of(new PlanStep.Repeat(body, 20), new PlanStep.Batch("finish", 1))), Map.of(), Map.of(), Set.of());
    }
    private static GraphPlan<String> prune(GraphPlan<String> original, Map<String, Long> stock) {
        var b = MissingMaterialExpansionTest.budget(100_000); GraphPlan<String> result;
        try (var pruning = new RefillWordPruning<>(original, stock, Set.of(), true, false, b)) {
            while (!pruning.step()) {} result = pruning.result();
        }
        check(b.reservedBytes() == 0, "Pruning workspace"); RefillWordPruningTest.literalVerify(result, stock, Set.of());
        for (var e : result.initialExact().entrySet()) check(e.getValue().compareTo(original.initialExact().getOrDefault(e.getKey(), BigInteger.ZERO)) <= 0, "Increased original withdrawals");
        for (var e : result.missingExact().entrySet()) check(e.getValue().compareTo(original.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO)) <= 0, "Increased original missing supply");
        return result;
    }
    private static void check(boolean value, String why) { checks++; if (!value) throw new AssertionError(why); }
}
