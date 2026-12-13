// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Independent primitive-arc replay for compiled and regrouped period guards. */
public final class JitTemplateProgramTest {
    public static void main(String[] args) {
        var random = new Random(20261212);
        for (int sample = 0; sample < 500; sample++) {
            var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
            var blocks = new ArrayList<PlanStep>();
            for (int i = 0; i < 4; i++) {
                String id = "r" + i;
                recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("k" + random.nextInt(3),
                        1 + random.nextInt(3))), Map.of("k" + random.nextInt(3), (long) (1 + random.nextInt(4)))));
                blocks.add(new PlanStep.Batch(id, 1 + random.nextInt(3)));
            }
            blocks.add(new PlanStep.Batch("r0", 1 + random.nextInt(3)));
            var body = new PlanStep.Sequence(blocks);
            var program = JitTemplateProgram.compile(body, recipes);
            var stock = new HashMap<String, Long>();
            for (int i = 0; i < 3; i++) {
                int margin = random.nextInt(40);
                stock.put("k" + i, random.nextBoolean() ? margin : Long.MAX_VALUE - margin);
            }
            compare(body, program.original(), stock, recipes);
            compare(program.grouped(), program.alternative(), stock, recipes);
        }
        shrinkAndRestore();
        wideFirstBlock();
        System.out.println("JitTemplateProgramTest PASS (1000 guard comparisons, partial grant, exact suffix)");
    }

    private static void compare(PlanStep.Sequence body, JitPeriodTemplate.Compact<String> rule,
                                Map<String, Long> stock, Map<String, GraphRecipe<String>> recipes) {
        var calls = new HashSet<String>();
        long actual = rule.limit(8, key -> {
            if (!calls.add(key)) throw new AssertionError("Duplicate forecast for " + key);
            return stock.get(key);
        });
        long expected = 0;
        while (expected < 8 && replay(body, expected + 1, stock, recipes)) expected++;
        if (expected != actual)
            throw new AssertionError("Expected " + expected + ", got " + actual + " for " + body + " " + stock);
    }

    private static boolean replay(PlanStep.Sequence body, long n, Map<String, Long> stock,
                                  Map<String, GraphRecipe<String>> recipes) {
        var have = new HashMap<>(stock);
        for (var step : body.children()) {
            var batch = (PlanStep.Batch) step;
            var recipe = recipes.get(batch.recipe());
            for (long i = 0; i < n * batch.runs(); i++) {
                for (var entry : recipe.inputs().entrySet()) {
                    long remaining = have.get(entry.getKey()) - entry.getValue();
                    if (remaining < 0) return false;
                    have.put(entry.getKey(), remaining);
                }
                for (var entry : recipe.outputs().entrySet()) {
                    long current = have.get(entry.getKey());
                    if (Long.MAX_VALUE - current < entry.getValue()) return false;
                    have.put(entry.getKey(), current + entry.getValue());
                }
            }
        }
        return true;
    }

    /** A verified (R G)^10 period repeated 46 times has 460 heads available.
     * Capping the first offer at 46 shrank it again on every subsequent turn. */
    private static void wideFirstBlock() {
        var back = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("c", 1)), Map.of("a", 1L));
        var grow = new GraphRecipe<>("g", "g", List.of(new GraphRecipe.Slot<>("a", 2), new GraphRecipe.Slot<>("b", 3)),
                Map.of("c", 3L, "a", 1L));
        // A distinct binding on the last G keeps this a nonprimitive-fold
        // test even when ordinary (RG)^10 is reduced before compilation.
        var last = new GraphRecipe<>("g2", "g2", grow.slots(), grow.outputs());
        var recipes = Map.of("r", back, "g", grow, "g2", last);
        var parts = new ArrayList<PlanStep>();
        for (int i = 0; i < 10; i++) {
            parts.add(new PlanStep.Batch("r", 1));
            parts.add(new PlanStep.Batch(i == 9 ? "g2" : "g", 1));
        }
        var stock = Map.of("c", 81L, "a", 1L, "b", 1380L);
        var plan = new GraphPlan<>("c", 920, true, new PlanStep.Repeat(new PlanStep.Sequence(parts), 46), recipes,
                stock, Map.of("c", 1L, "a", 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var scheduler = new JitGraphScheduler<>(plan, null);
        if (!scheduler.requestTemplate(Runnable::run) || scheduler.poll(0).runs() != 460 ||
                scheduler.limit(81, stock::get) != 80) throw new AssertionError("Artificially narrowed a folded period");
        if (scheduler.limit(460, k -> k.equals("c") ? 1L : stock.get(k)) != 1)
            throw new AssertionError("Reused an unfunded merged window");
        scheduler.accepted(1);
        if (scheduler.metrics().regrouped() != 0) throw new AssertionError("Stale choice after shrinking inventory");
        parts.set(19, new PlanStep.Batch("g", 1));
        var primitive = new PlanStep.Repeat(new PlanStep.Sequence(parts), 46);
        scheduler = new JitGraphScheduler<>(plan, primitive);
        if (scheduler.poll(0).runs() != 460 || scheduler.limit(81, stock::get) != 81)
            throw new AssertionError("Lost the last funded primitive period");
    }

    private static void shrinkAndRestore() {
        var grow = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("a", 1)), Map.of("b", 1L));
        var back = new GraphRecipe<>("g", "g", List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("a", 1L, "out", 1L));
        // Keep the alternative regrouping path distinct from exact factoring.
        var last = new GraphRecipe<>("g2", "g2", back.slots(), back.outputs());
        var recipes = Map.of("r", grow, "g", back, "g2", last);
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("r", 1), new PlanStep.Batch("g", 1),
                new PlanStep.Batch("r", 1), new PlanStep.Batch("g2", 1)));
        var plan = new GraphPlan<>("out", 40, true, new PlanStep.Repeat(body, 20), recipes,
                Map.of("a", 12L), Map.of("a", 12L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var scheduler = new JitGraphScheduler<>(plan, null);
        if (!scheduler.requestTemplate(Runnable::run) || !scheduler.poll(0).recipe().equals("r"))
            throw new AssertionError("No template");
        if (scheduler.limit(20, key -> key.equals("a") ? 12 : 0) != 12)
            throw new AssertionError("Lost the input bound");
        scheduler.accepted(3);
        if (scheduler.metrics().regrouped() != 1) throw new AssertionError("No regrouping");
        var remaining = scheduler.snapshot();
        var restored = new JitGraphScheduler<>(plan, remaining);
        var paid = new HashMap<>(Map.of("a", 9L, "b", 3L, "out", 0L));
        int advances = 0;
        while (!restored.finished()) {
            var step = restored.poll(advances++, paid::get, paid::get);
            if (step == null || advances > 100) throw new AssertionError("Stranded residual");
            var recipe = recipes.get(step.recipe());
            String input = recipe.inputs().keySet().iterator().next();
            long count = restored.limit(Math.min(step.runs(), paid.get(input)), paid::get);
            if (count <= 0) throw new AssertionError("Unfunded suffix");
            paid.merge(input, -count, Long::sum);
            recipe.outputs().forEach((key, amount) -> paid.merge(key, amount * count, Long::sum));
            restored.accepted(count);
        }
        if (!paid.equals(Map.of("a", 12L, "b", 0L, "out", 40L))) throw new AssertionError("Bad residual " + paid);
    }
}
