// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Literal execution and conservation oracles for tandem-block refill pruning. */
public final class RefillWordBlocksTest {
    private static int checks;
    private record Fixture(List<GraphRecipe<String>> recipes, GraphPlan<String> plan, long needed) {}
    private static Fixture fixture(int length, long gain, long seed, long joint, int shape, boolean reverse, Map<String, Long> stock) {
        return fixture(length, gain, seed, joint, shape, reverse, stock, true);
    }
    private static Fixture fixture(int length, long gain, long seed, long joint, int shape, boolean reverse,
                                   Map<String, Long> stock, boolean preserve) {
        var recipes = new ArrayList<GraphRecipe<String>>(); var body = new ArrayList<PlanStep>();
        for (int i = 0; i < length; i++) {
            var in = new LinkedHashMap<String, Long>(); in.put(i == 0 ? "A" : "m" + i, i == 0 ? 3L : 2L);
            if (i == 0) { in.put("feed", 1L); in.put("tool", 1L); }
            var out = new LinkedHashMap<String, Long>(); out.put(i == length - 1 ? "A" : "m" + (i + 1), i == length - 1 ? 3 + gain : 2L);
            if (i == length - 1) { out.put("tool", 1L); out.put("joint", 1L); }
            recipes.add(MissingMaterialExpansionTest.recipe("r" + i, in, out)); body.add(new PlanStep.Batch("r" + i, 1));
        }
        // Completing only the delivery can leave A=0. A PRESERVE word must
        // also retain the three A needed to start another literal cycle.
        long retained = preserve ? Math.max(seed, 3) : seed;
        long demand = 3 + 4 * gain, needed = Math.max((demand + retained - 3 + gain - 1) / gain, joint);
        long originalNeeded = Math.max((demand + seed - 3 + gain - 1) / gain, joint);
        var in = new LinkedHashMap<String, Long>(); in.put("A", demand); if (joint > 0) in.put("joint", joint);
        recipes.add(MissingMaterialExpansionTest.recipe("finish", in, Map.of("G", 1L)));
        var word = new ArrayList<PlanStep>(); var shared = new PlanStep.Sequence(body);
        for (int j = 0; j < originalNeeded + 4; j++) {
            if (shape == 0) for (int i = 0; i < length; i++) word.add(new PlanStep.Batch("r" + i, 1));
            else word.add(shape == 1 ? shared : new PlanStep.Sequence(List.of(new PlanStep.Sequence(body))));
        }
        word.add(new PlanStep.Batch("finish", 1)); if (reverse) Collections.reverse(recipes);
        var seeds = new LinkedHashMap<String, Long>(); seeds.put("tool", 1L); if (retained > 0) seeds.put("A", retained);
        return new Fixture(recipes, RefillWordPruningTest.preservation(
                RefillWordPruningTest.literalPlan(recipes, new PlanStep.Sequence(word), seeds, stock, Set.of()), preserve), needed);
    }
    public static void main(String[] args) throws Exception {
        families(); preservationModes(); exactRegrouping(); contracts();
        RefillWordPruningTest.lifecycle(sample(), Map.of());
        System.out.println("RefillWordBlocksTest: assertions=" + checks);
    }
    private static void preservationModes() {
        for (int length : new int[] {2, 8}) for (long gain : new long[] {1, 2}) for (long seed : new long[] {0, 3}) {
            var ordinary = fixture(length, gain, seed, 0, 0, false, Map.of(), false);
            var result = prune(ordinary.plan, Map.of(), Set.of(), true);
            check(result.patternTimesExact().get("r0").longValueExact() == ordinary.needed,
                    "Ordinary consumption lost the original exact feed bound");
            if (seed != 0) continue;
            // The same original word has enough surplus for a restart even
            // without an explicit A reserve. Pruning must not erase it.
            var implicit = RefillWordPruningTest.preservation(ordinary.plan, true);
            result = prune(implicit, Map.of(), Set.of(), true);
            var summary = SequenceSummary.of(result.steps(), result.recipes());
            check(result.initialExact().get("A").add(summary.delta("A")).compareTo(BigInteger.valueOf(3)) >= 0,
                    "Implicit startup was removed by block pruning");
        }
    }
    private static void families() {
        for (int length : new int[] {2, 3, 5, 8}) for (long gain : new long[] {1, 2}) for (long seed : new long[] {0, 3})
            for (long joint : new long[] {0, 8}) for (int shape = 0; shape < 3; shape++) for (boolean reverse : List.of(false, true)) {
                var stock = Map.of("feed", shape * 3L, "tool", 1L);
                var f = fixture(length, gain, seed, joint, shape, reverse, stock);
                var p = prune(f.plan, stock, Set.of(), true);
                long actual = p.patternTimesExact().get("r0").longValueExact();
                check(actual == f.needed, "Flat cycle bound " + length + "/" + gain + "/" + seed + "/" + joint + "/" + shape + ": " + actual + " != " + f.needed);
                for (int i = 1; i < length; i++) check(p.patternTimesExact().get("r" + i).longValueExact() == actual, "Split an ordered cycle");
                check(p.initialExact().get("feed").longValueExact() == actual, "Feed conservation");
                check(p.initialExact().get("tool").equals(BigInteger.ONE) && p.seeds().equals(f.plan.seeds()), "Lost shared tool or final seed");
                if (shape == 0 && !reverse) {
                    var b = MissingMaterialExpansionTest.budget(100_000);
                    var catalog = new ArrayList<>(f.recipes);
                // Exercise growth after normal upstream expansion.
                    for (int i = 0; i < 8; i++) catalog.add(MissingMaterialExpansionTest.recipe("feed" + i,
                            Map.of(i == 7 ? "raw" : "feed" + (i + 1), 1L), Map.of(i == 0 ? "feed" : "feed" + i, 1L)));
                    try (var expansion = new MissingMaterialExpansion<>(new GraphCompiler<>(catalog), f.plan, stock, Set.of(), Set.of(), true, false, b)) {
                        while (!expansion.step()) {}
                        var expected = new LinkedHashMap<>(p.missingExact()); expected.put("raw", expected.remove("feed"));
                        check(expansion.result().missingExact().equals(expected), "Expansion result " + length + "/" + gain + "/" + seed + "/" + joint + ": " + expansion.result().missingExact() + " != " + expected + "; work=" + b.nodes());
                    }
                    check(b.reservedBytes() == 0, "Expansion workspace");
                }
            }
    }
    private static void exactRegrouping() {
        var random = new Random(19102931);
        for (int test = 0; test < 200; test++) {
            var flat = new ArrayList<PlanStep>(); int width = 2 + random.nextInt(15);
            var body = new ArrayList<PlanStep>();
            for (int i = 0; i < width; i++) body.add(new PlanStep.Batch("r" + random.nextInt(5), random.nextInt(4)));
            for (int i = 0; i < 2 + random.nextInt(5); i++) flat.addAll(body);
            flat.add(new PlanStep.Batch("finish", 1));
            var reversed = new ArrayList<>(flat); Collections.reverse(reversed);
            var b = MissingMaterialExpansionTest.budget(100_000);
            try (var blocks = new RefillWordBlocks(reversed, b, 2)) {
                while (!blocks.step()) {}
                check(blocks.result() != null, "Failed to recognize a tandem block");
                check(events(blocks.result()).equals(flat), "Grouping changed order, counts or zero batch boundaries");
            }
            check(b.reservedBytes() == 0, "Regrouping workspace");
        }
        // Distinct deeply nested nodes must not invoke recursive record equality;
        // identical opaque nodes count by occurrence without expanding the repeat.
        PlanStep deep = new PlanStep.Batch("a", 1), other = new PlanStep.Batch("a", 1);
        for (int i = 0; i < 10_000; i++) { deep = new PlanStep.Repeat(deep, Long.MAX_VALUE); other = new PlanStep.Repeat(other, Long.MAX_VALUE); }
        var atom = new PlanStep.Batch("b", 2);
        var reverse = List.of(atom, deep, atom, deep, atom, other);
        var b = MissingMaterialExpansionTest.budget(1000);
        try (var blocks = new RefillWordBlocks(reverse, b, 2)) {
            while (!blocks.step()) {}
            check(blocks.result() != null && b.nodes() < 100, "Expanded opaque nested repeats");
        }
        check(b.reservedBytes() == 0, "Deep comparison workspace");
    }
    private static List<PlanStep> events(PlanStep step) {
        var events = new ArrayList<PlanStep>(); var todo = new ArrayDeque<PlanStep>(); todo.push(step);
        while (!todo.isEmpty()) {
            var next = todo.pop();
            if (next instanceof PlanStep.Batch) events.add(next);
            else if (next instanceof PlanStep.Sequence s) for (int i = s.children().size() - 1; i >= 0; i--) todo.push(s.children().get(i));
            else { var r = (PlanStep.Repeat) next; check(r.times() < 100, "Oracle bound"); for (int i = 0; i < r.times(); i++) todo.push(r.body()); }
        }
        return events;
    }
    private static void contracts() {
        var f = fixture(2, 1, 0, 0, 0, false, Map.of());
        var p = prune(f.plan, Map.of(), Set.of("feed"), true);
        check(!p.missingExact().containsKey("feed"), "External feed reported missing");
        var recipes = new ArrayList<>(f.recipes);
        var first = recipes.get(0); var slots = new ArrayList<>(first.slots());
        slots.add(new GraphRecipe.Slot<>("configuration", 1L, 0, true));
        recipes.set(0, new GraphRecipe<>(first.id(), "physical", slots, first.outputs()));
        var original = RefillWordPruningTest.literalPlan(recipes, f.plan.steps(), f.plan.seeds(), Map.of(), Set.of());
        check(prune(original, Map.of(), Set.of(), true) == original, "Changed consumed configuration pushes");
        recipes = new ArrayList<>(f.recipes); var last = recipes.get(1); var outputs = new LinkedHashMap<>(last.outputs()); outputs.put("G", 1L);
        recipes.set(1, new GraphRecipe<>(last.id(), last.binding(), last.slots(), outputs));
        original = RefillWordPruningTest.literalPlan(recipes, f.plan.steps(), f.plan.seeds(), Map.of(), Set.of());
        p = prune(original, Map.of(), Set.of(), true);
        check(p.patternTimesExact().equals(original.patternTimesExact()), "Lost forced target credit");
        check(prune(original, Map.of(), Set.of(), false).initialExact().get("feed").compareTo(original.initialExact().get("feed")) < 0, "Unforced surplus kept");
    }
    private static GraphPlan<String> sample() {
        var recipes = List.of(MissingMaterialExpansionTest.recipe("make", Map.of("A", 1L, "feed", 1L), Map.of("B", 1L)),
                MissingMaterialExpansionTest.recipe("back", Map.of("B", 1L), Map.of("A", 2L)),
                MissingMaterialExpansionTest.recipe("finish", Map.of("A", 10L), Map.of("G", 1L)));
        var steps = new ArrayList<PlanStep>();
        for (int i = 0; i < 20; i++) { steps.add(new PlanStep.Batch("make", 1)); steps.add(new PlanStep.Batch("back", 1)); }
        steps.add(new PlanStep.Batch("finish", 1));
        return RefillWordPruningTest.literalPlan(recipes, new PlanStep.Sequence(steps), Map.of(), Map.of(), Set.of());
    }
    private static GraphPlan<String> prune(GraphPlan<String> original, Map<String, Long> stock, Set<String> external, boolean force) {
        var b = MissingMaterialExpansionTest.budget(100_000); GraphPlan<String> result;
        try (var work = new RefillWordPruning<>(original, stock, external, force, false, b)) {
            while (!work.step()) {} result = work.result();
        }
        check(b.reservedBytes() == 0, "Leaked pruning workspace");
        RefillWordPruningTest.literalVerify(result, stock, external);
        for (var e : result.initialExact().entrySet()) check(e.getValue().compareTo(original.initialExact().getOrDefault(e.getKey(), BigInteger.ZERO)) <= 0, "Increased initial supply");
        for (var e : result.missingExact().entrySet()) check(e.getValue().compareTo(original.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO)) <= 0, "Increased missing supply");
        return result;
    }
    private static void check(boolean value, String why) { checks++; if (!value) throw new AssertionError(why); }
}
