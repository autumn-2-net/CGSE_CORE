// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** Replay each candidate independently, including every smaller admitted window. */
public final class JitTemplateAlternativesTest {
    private static final Map<String, GraphRecipe<String>> RECIPES = Map.of(
            "A", new GraphRecipe<>("A", "A", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("y", 1L)),
            "T", new GraphRecipe<>("T", "T", List.of(new GraphRecipe.Slot<>("z", 1)), Map.of("w", 1L)),
            "B", new GraphRecipe<>("B", "B", List.of(new GraphRecipe.Slot<>("y", 2),
                    new GraphRecipe.Slot<>("w", 1)), Map.of("x", 2L, "z", 1L)),
            "C", new GraphRecipe<>("C", "C", List.of(new GraphRecipe.Slot<>("w", 1)),
                    Map.of("z", 1L, "product", 1L)));

    public static void main(String[] args) {
        partialFold();
        checkGuards();
        bounds();
        System.out.println("JitTemplateAlternativesTest PASS");
    }

    private static PlanStep.Sequence body(String ids) {
        var blocks = new ArrayList<PlanStep>();
        for (int i = 0; i < ids.length(); i++) blocks.add(new PlanStep.Batch(ids.substring(i, i + 1), 1));
        return new PlanStep.Sequence(blocks);
    }

    private static void partialFold() {
        var body = body("ATABTC");
        var basic = JitTemplateProgram.compile(body, RECIPES);
        check(basic.equals(JitTemplateProgram.compile(body, RECIPES, false)), "legacy overload changed");
        check(basic.alternatives().size() == 1, "short mode must only offer the full fold");
        var program = JitTemplateProgram.compile(body, RECIPES, true);
        check(program.grouped().equals(basic.grouped()) && program.alternative().equals(basic.alternative()) &&
                program.alternatives().containsAll(basic.alternatives()), "lost original fold");
        // Only B restores z before the second T. Folding both T blocks together
        // fails at the first period, but the two A blocks can share a grant.
        var stock = Map.of("x", 2L, "z", 1L);
        check(program.original().limit(8, k -> stock.getOrDefault(k, 0L)) == 1, "original window");
        check(program.alternative().limit(8, k -> stock.getOrDefault(k, 0L)) == 0, "unfunded full fold");
        var partial = program.alternatives().stream().filter(candidate ->
                candidate.body().children().size() == 5 && candidate.body().children().get(0).equals(
                        new PlanStep.Batch("A", 2)) && candidate.guard().limit(8, k -> stock.getOrDefault(k, 0L)) == 1)
                .findFirst().orElseThrow(() -> new AssertionError("missing useful partial fold"));
        var baseline = new HashMap<>(stock);
        var merged = new HashMap<>(stock);
        for (int n = 1; n <= 4; n++) {
            check(replay(body, 1, baseline) && replay(partial.body(), 1, merged), "unfunded period");
            check(baseline.equals(merged) && merged.get("x") == 2 && merged.get("z") == 1 &&
                    merged.get("product") == n, "target or seed drift");
        }
    }

    private static void checkGuards() {
        var random = new Random(20261213);
        for (String ids : List.of("ATABTC", "ATBC", "AATTBC", "ATAATBC")) {
            var source = body(ids);
            var program = JitTemplateProgram.compile(source, RECIPES, true);
            var seen = new HashSet<PlanStep.Sequence>();
            seen.add(source);
            check(!program.alternatives().isEmpty() && program.alternatives().size() <= 4, "candidate bound");
            for (var candidate : program.alternatives()) {
                var steps = candidate.body();
                check(seen.add(steps), "duplicate candidate");
                check(((PlanStep.Batch) steps.children().get(0)).recipe().equals("A"), "changed binding");
                check(PlanCountComputation.of(steps).equals(PlanCountComputation.of(source)), "changed counts");
                for (int sample = 0; sample < 64; sample++) {
                    var stock = new HashMap<String, Long>();
                    for (String key : List.of("x", "y", "z", "w", "product")) {
                        long margin = random.nextInt(12);
                        stock.put(key, random.nextBoolean() ? margin : Long.MAX_VALUE - margin);
                    }
                    long allowed = candidate.guard().limit(6, stock::get);
                    for (int n = 1; n <= 6; n++) {
                        boolean funded = replay(steps, n, new HashMap<>(stock));
                        check(funded == (n <= allowed), "window " + n + " for " + steps + " with " + stock);
                        if (!funded) break;
                    }
                }
            }
        }
    }

    private static boolean replay(PlanStep.Sequence steps, int periods, Map<String, Long> have) {
        for (var step : steps.children()) {
            var batch = (PlanStep.Batch) step;
            var recipe = RECIPES.get(batch.recipe());
            for (long i = 0; i < periods * batch.runs(); i++) {
                for (var slot : recipe.slots()) {
                    long amount = have.getOrDefault(slot.key(), 0L);
                    if (amount < slot.amount()) return false;
                    have.put(slot.key(), amount - slot.amount());
                }
                for (var output : recipe.outputs().entrySet()) {
                    long amount = have.getOrDefault(output.getKey(), 0L);
                    if (Long.MAX_VALUE - amount < output.getValue()) return false;
                    have.put(output.getKey(), amount + output.getValue());
                }
            }
        }
        return true;
    }

    private static void bounds() {
        var overflow = new PlanStep.Sequence(List.of(new PlanStep.Batch("A", Long.MAX_VALUE),
                new PlanStep.Batch("T", 1), new PlanStep.Batch("A", 1)));
        check(JitTemplateProgram.compile(overflow, RECIPES, true).alternatives().isEmpty(), "count overflow");
        var wide = JitTemplateProgram.compile(body("ATBC".repeat(16)), RECIPES, true);
        check(wide.alternatives().size() == 1, "64-block budget");
        var recipes = new HashMap<>(RECIPES);
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < 300; i++) slots.add(new GraphRecipe.Slot<>("raw" + i, 1));
        recipes.put("C", new GraphRecipe<>("C", "C", slots, Map.of("product", 1L)));
        check(JitTemplateProgram.compile(body("ATABTC"), recipes, true).alternatives().size() == 1, "port budget");
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
