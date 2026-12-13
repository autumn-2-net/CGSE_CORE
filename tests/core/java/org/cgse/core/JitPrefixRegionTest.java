// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;

/** A non-head group must pass both the original-boundary and crossing proofs.
 * Replay every remaining operation directly, independently of row summaries. */
public final class JitPrefixRegionTest {
    private static final long MAX = Long.MAX_VALUE;
    private final Random random = new Random(70541);
    private int crossings, shrinks, merged;

    public static void main(String[] args) {
        var test = new JitPrefixRegionTest();
        for (boolean compiled : new boolean[] {false, true}) {
            // The first two constraints affect later columns only. The last
            // two bind only when a real payment moves in front of the prefix.
            for (int grant = 1; grant <= 3; grant++) {
                test.run(3, 8, 8, 8, 1, false, compiled, grant);
                test.run(8, 3, 8, 8, 1, false, compiled, grant);
                test.run(8, 8, 3, 8, 1, false, compiled, grant);
                test.run(8, 8, 8, 3, 1, false, compiled, grant);
            }
            test.run(5, 5, 0, 8, 1, false, compiled, 0);
            test.run(5, 5, 8, 0, 1, false, compiled, 0);
            for (int i = 0; i < 80; i++) {
                int width = 1 + test.random.nextInt(3);
                test.run(width + test.random.nextInt(9), width + test.random.nextInt(9),
                        test.random.nextInt(12), test.random.nextInt(12), width, i % 2 == 0, compiled, -1);
            }
        }
        check(test.crossings > 0 && test.shrinks > 0 && test.merged > 0, "coverage");
        System.out.println("JitPrefixRegionTest PASS crossings=" + test.crossings +
                " shrinks=" + test.shrinks + " regrouped=" + test.merged);
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.forEach((key, n) -> slots.add(new GraphRecipe.Slot<>(key, n)));
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private void run(int seed, int zRoom, int spareA, int spareY, int width,
                     boolean fold, boolean compiled, int firstGrant) {
        // P temporarily holds A, consumes seed and permanently fills Z.
        // Q drains the transient Y peak. Neither seed nor Z occurs in R.
        int rounds = 8;
        long total = (fold ? 2L : 1L) * rounds * width;
        var recipes = new HashMap<String, GraphRecipe<String>>();
        recipes.put("p", recipe("p", Map.of("a", 5L, "seed", 5L, "fuel", 2L),
                Map.of("a", 5L, "y", 5L, "z", 5L)));
        recipes.put("q", recipe("q", Map.of("y", 5L), Map.of("mark", 1L)));
        recipes.put("r", recipe("r", Map.of("a", 1L, "fuel", 1L), Map.of("b", 1L, "y", 1L)));
        recipes.put("g", recipe("g", Map.of("b", 1L, "seed", 1L), Map.of("c", 1L, "z", 1L)));
        for (String id : List.of("h", "other"))
            recipes.put(id, recipe(id, Map.of("c", 1L, "y", 1L, "z", 1L),
                    Map.of("a", 1L, "seed", 1L, "out", 1L)));
        var blocks = new ArrayList<PlanStep>();
        for (String id : fold ? List.of("r", "g", "h", "r", "g", "other") : List.of("r", "g", "h"))
            blocks.add(new PlanStep.Batch(id, width));
        var root = new PlanStep.Sequence(List.of(new PlanStep.Batch("p", 1), new PlanStep.Batch("q", 1),
                new PlanStep.Repeat(new PlanStep.Sequence(blocks), rounds)));
        var stock = new HashMap<>(Map.of("a", 5L + spareA, "y", MAX - 5 - spareY, "seed", 5L + seed,
                "z", MAX - 5 - zRoom, "fuel", total + 2));
        var plan = new GraphPlan<>("out", total, true, root, recipes, stock, Map.of("seed", (long) seed),
                Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var expected = new HashMap<>(stock);
        var counts = new HashMap<String, Long>();
        replay(root, recipes, expected, counts);
        var scheduler = new JitGraphScheduler<>(plan, null);
        if (compiled) check(scheduler.requestTemplate(Runnable::run), "submit short proof");
        for (String prefix : List.of("p", "q")) {
            check(scheduler.poll(0).recipe().equals(prefix), "prefix");
            scheduler.retry(4);
        }
        var transit = new HashMap<String, Long>();
        var accepted = new HashMap<String, Long>();
        for (int tick = 1; !scheduler.finished(); tick++) {
            check(tick < 2000, "stalled order");
            if (tick % 3 == 0) {
                transit.forEach((key, n) -> stock.merge(key, n, Math::addExact));
                transit.clear();
            }
            var forecast = new HashMap<>(stock);
            transit.forEach((key, n) -> forecast.merge(key, n, Math::addExact));
            var batch = scheduler.poll(tick, key -> stock.getOrDefault(key, 0L), key -> forecast.getOrDefault(key, 0L));
            if (batch == null) continue;
            var recipe = recipes.get(batch.recipe());
            long request = batch.runs();
            for (var port : recipe.inputs().entrySet())
                request = Math.min(request, stock.getOrDefault(port.getKey(), 0L) / port.getValue());
            for (var port : recipe.outputs().entrySet()) {
                long net = port.getValue() - recipe.inputs().getOrDefault(port.getKey(), 0L);
                if (net > 0) request = Math.min(request, (MAX - forecast.getOrDefault(port.getKey(), 0L)) / net);
            }
            long limit = scheduler.limit(request, key -> forecast.getOrDefault(key, 0L));
            check(limit >= 0 && limit <= request, "physical bound");
            if (tick == 1) {
                check(!scheduler.atHead() && batch.recipe().equals("r"), "early R");
                if (firstGrant >= 0) {
                    long exact = Math.min(Math.min(seed, zRoom), Math.min(spareA, spareY));
                    check(limit == exact, "expected " + exact + " got " + limit);
                }
            }
            if (limit == 0) {
                scheduler.retry(tick + 1);
                continue;
            }
            long grant = tick == 1 && firstGrant > 0 ? firstGrant : 1 + random.nextInt((int) limit);
            check(grant <= limit, "provider grant");
            if (grant < limit) shrinks++;
            if (!scheduler.atHead() && grant > width) crossings++;
            // The full physical payment precedes any return. Keep accepted
            // outputs in flight for subsequent dispatches within this window.
            for (var port : recipe.inputs().entrySet())
                check(stock.merge(port.getKey(), -port.getValue() * grant, Math::addExact) >= 0, "unpaid");
            recipe.outputs().forEach((key, n) -> transit.merge(key, n * grant, Math::addExact));
            accepted.merge(batch.recipe(), grant, Long::sum);
            scheduler.accepted(grant);
            var trial = new HashMap<>(stock);
            transit.forEach((key, n) -> trial.merge(key, n, Math::addExact));
            var all = new HashMap<>(accepted);
            replay(scheduler.snapshot(), recipes, trial, all);
            check(trial.equals(expected) && all.equals(counts), "residual changed contract");
        }
        merged += (int) scheduler.metrics().regrouped();
        check(accepted.equals(counts) && expected.get("seed") == seed && expected.get("out") == total, "settlement");
    }

    // Only tiny test fixtures are expanded. No scheduler or solver summaries.
    private static void replay(PlanStep step, Map<String, GraphRecipe<String>> recipes,
                               Map<String, Long> stock, Map<String, Long> counts) {
        if (step instanceof PlanStep.Batch batch) {
            var recipe = recipes.get(batch.recipe());
            counts.merge(batch.recipe(), batch.runs(), Long::sum);
            for (long i = 0; i < batch.runs(); i++) {
                for (var port : recipe.inputs().entrySet())
                    check(stock.merge(port.getKey(), -port.getValue(), Math::addExact) >= 0, "residual shortfall");
                recipe.outputs().forEach((key, n) -> stock.merge(key, n, Math::addExact));
            }
        } else if (step instanceof PlanStep.Repeat loop) {
            for (long i = 0; i < loop.times(); i++) replay(loop.body(), recipes, stock, counts);
        } else for (var part : ((PlanStep.Sequence) step).children()) replay(part, recipes, stock, counts);
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
