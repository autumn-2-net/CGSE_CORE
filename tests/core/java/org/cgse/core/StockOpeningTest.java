// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Finite turnover stock is spent differently by alternative production routes. */
public final class StockOpeningTest {
    private static GraphRecipe<String> rule(String id, Map<String, Long> input, Map<String, Long> output) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        input.forEach((key, value) -> slots.add(new GraphRecipe.Slot<>(key, value, slots.size())));
        return new GraphRecipe<>(id, id, slots, output);
    }

    private static List<GraphRecipe<String>> recipes(boolean forced) {
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(rule("open", Map.of("raw", 2L), Map.of("tool", 2L)));
        rules.add(rule("repeat", Map.of("tool", 2L), Map.of("tool", 4L, "u", 1L)));
        rules.add(rule("finish", Map.of("p", 1L, "q", 1L, "u", 1L), Map.of("T", 1L)));
        rules.add(rule("startup", Map.of("a", 11L, "tool", 2L), Map.of("a", 8L, "tool", 3L, "p", 1L)));
        rules.add(rule("costly", Map.of("a", 6L, "tool", 2L), Map.of("a", 1L, "tool", 3L, "q", 1L)));
        rules.add(rule("supply", Map.of("raw", 2L), Map.of("b", 5L)));
        rules.add(rule("alternate", Map.of("b", 5L), Map.of("b", 3L, "q", 1L)));
        if (forced) rules.add(rule("spare", Map.of("tool", 2L), Map.of("tool", 5L, "u", 1L)));
        return rules;
    }

    private static void search(boolean forced, int cancelAt, long memory) {
        var recipes = recipes(forced);
        var stock = Map.of("a", forced ? 48L : 23L, "raw", forced ? 2L : 8L);
        // Five starts need 11 + 4*3 = 23. The last return may be used afterwards.
        // With no spare raw, make all five q directly, paying another 25 a.
        var keys = new LinkedHashSet<String>();
        keys.add("T");
        for (var r : recipes) {
            keys.addAll(r.inputs().keySet());
            keys.addAll(r.outputs().keySet());
        }
        var budget = new PlanningBudget(0, 64_000, 64_000, 8192, memory, () -> false, System::nanoTime, true);
        int steps = 0;
        boolean cancelled = false;
        try (var walk = CapturedStockFrontier.fixed(recipes, keys, k -> 1, "T", 5, stock,
                Set.of(), Map.of(), false, budget)) {
            if (walk == null) {
                if (memory >= 1L << 20) throw new AssertionError("admission");
                return;
            }
            while (true) {
                if (steps++ == cancelAt) budget.cancel();
                if (walk.step()) break;
            }
            if (walk.steps() == null && memory < 1L << 20) return;
            if (!(walk.steps() instanceof PlanStep.Sequence sequence)) throw new AssertionError(budget.diagnostics());
            var left = new HashMap<>(stock);
            for (var child : sequence.children()) {
                var batch = (PlanStep.Batch) child;
                var r = recipes.stream().filter(next -> next.id().equals(batch.recipe())).findFirst().orElseThrow();
                if (batch.runs() != 1) throw new AssertionError(batch);
                r.inputs().forEach((key, amount) -> {
                    if (left.merge(key, -amount, Long::sum) < 0) throw new AssertionError(key);
                });
                r.outputs().forEach((key, amount) -> left.merge(key, amount, Long::sum));
            }
            if (left.getOrDefault("T", 0L) != 5L) throw new AssertionError(left);
        } catch (CancellationException expected) {
            cancelled = true;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("frontier leak");
        }
        if (cancelled != (cancelAt >= 0 && steps > cancelAt)) throw new AssertionError("cancellation");
    }

    // A single lot consumes R and S together. The tool has to be returned
    // before the last delivery spends it. The first lot supplies three more
    // units, so a total of four needs exactly one lot.
    private static void pricedSources() {
        for (int width : new int[]{ 3, 64, 65 }) {
            for (boolean reverse : new boolean[]{ false, true }) {
                var rules = new ArrayList<GraphRecipe<String>>();
                rules.add(rule("drain", Map.of("tool", 1L), Map.of("T", 1L)));
                rules.add(rule("use", Map.of("mid", 1L), Map.of("T", 1L)));
                for (int i = 2; i < width; i++) {
                    long lots = width - i;
                    rules.add(rule("supply" + i, Map.of("R", 7 * lots, "S", 11 * lots, "tool", 1L),
                            Map.of("mid", 3L, "tool", 1L)));
                }
                if (reverse) Collections.reverse(rules);
                var stock = Map.of("tool", 1L, "R", 6L, "S", 9L);
                var b = new PlanningBudget(0, 160_000, 160_000, 8192, 1L << 20,
                        () -> false, System::nanoTime, true);
                try (var walk = CapturedStockFrontier.priced(new GraphCompiler<>(rules), "T", 4, stock, b)) {
                    if (walk == null) throw new AssertionError("paired terminals");
                    while (!walk.step()) {}
                    if (walk.steps() == null || !walk.stockExhausted() ||
                            !walk.refill().equals(Map.of("R", java.math.BigInteger.ONE, "S", java.math.BigInteger.TWO)))
                        throw new AssertionError(b.diagnostics());
                }
                rules.add(rule("independent", Map.of("R", 7L), Map.of("T", 1L)));
                try (var walk = CapturedStockFrontier.priced(new GraphCompiler<>(rules), "T", 4, stock, b)) {
                    if (walk != null) throw new AssertionError("independent purchases merged");
                }
                if (b.reservedBytes() != 0) throw new AssertionError("frontier leak");
            }
        }
    }

    private static void rawRatios() {
        long lot = Long.MAX_VALUE / 15;
        var target = Map.of("T", 1L);
        var a = rule("a", Map.of("R", 6 * lot, "S", 9 * lot), target);
        var b = rule("b", Map.of("R", 10 * lot, "S", 15 * lot), target);
        var off = rule("off", Map.of("R", 10 * lot, "S", 15 * lot - 1), target);
        var partial = rule("partial", Map.of("R", 6 * lot), target);
        var budget = new PlanningBudget(0, 64_000, 64_000, 8192, 1L << 20,
                () -> false, System::nanoTime, true);
        for (var other : List.of(b, off, partial)) {
            for (var pair : List.of(List.of(a, other), List.of(other, a))) {
                try (var walk = CapturedStockFrontier.priced(new GraphCompiler<>(pair), "T", 1,
                        Map.of(), budget)) {
                    if ((walk != null) != (other == b)) throw new AssertionError(pair);
                }
                if (budget.reservedBytes() != 0) throw new AssertionError("raw ratio scratch leaked");
            }
        }
    }

    public static void main(String[] args) {
        rawRatios();
        pricedSources();
        for (boolean forced : new boolean[] { false, true }) {
            search(forced, -1, 32L << 20);
            for (int step = 0; step < 12; step++) search(forced, step, 32L << 20);
            for (long memory : new long[] { 1024, 4608, 6752, 7900, 12800 }) search(forced, -1, memory);
        }
    }
}
