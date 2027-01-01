// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Finite, unrelated raw inputs and a shared per-firing resource. */
public final class StockMeteredTest {
    private static GraphRecipe<String> rule(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static PlanningBudget budget(long compilation, long bytes) {
        return new PlanningBudget(0, 120_000, compilation, 0, bytes, () -> false, System::nanoTime);
    }

    private static void replay(PlanStep steps, GraphCompiler<String> graph, Map<String, Long> stock, long amount) {
        var bindings = new HashMap<String, GraphRecipe<String>>();
        for (var rule : graph.catalog()) bindings.put(rule.id(), rule);
        var summary = PrimitivePlanOracle.summary(steps, bindings, new IdentityHashMap<>());
        summary.need().forEach((key, need) -> {
            if (need.compareTo(PlanningInventory.exactAmount(stock, key)) > 0) throw new AssertionError(key);
        });
        if (summary.delta().getOrDefault("T", BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) < 0)
            throw new AssertionError(summary);
    }

    private enum Expect { FUNDED, EXHAUSTED, OPEN }

    private static long opening(GraphCompiler<String> graph, Map<String, Long> stock, long amount, Expect expected) {
        var b = budget(120_000, 1L << 20);
        long admission;
        try (var walk = CapturedStockFrontier.metered(graph, "T", amount, stock, b)) {
            if (walk == null) throw new AssertionError("stock frontier declined");
            admission = b.compilationWork();
            while (!walk.step()) {}
            if (walk.stockExhausted() != (expected == Expect.EXHAUSTED) || !walk.refill().isEmpty()) throw new AssertionError("stock-only scope");
            if (expected == Expect.FUNDED && walk.steps() == null ||
                    expected == Expect.EXHAUSTED && walk.steps() != null) throw new AssertionError(b.diagnostics());
            if (walk.steps() != null) replay(walk.steps(), graph, stock, amount);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("stock frontier leak");
        return admission;
    }

    private static void plan(GraphCompiler<String> graph, Map<String, Long> stock, boolean preview) {
        var b = budget(120_000, 16L << 20);
        var work = new GraphPlanner<>(graph).begin("T", 1, stock, false, true, b).missingPreview(preview);
        try {
            while (!work.step()) {}
            var plan = work.result();
            if (!plan.status().executable() || !plan.missingExact().isEmpty()) throw new AssertionError(plan.status());
            PlanVerifier.verify(plan);
            replay(plan.steps(), graph, stock, 1);
        } finally { work.close(); }
        if (b.reservedBytes() != 0) throw new AssertionError("planning leak");
    }

    private static void independentDebits() {
        // The cheaper payment leaves more fuel but spends the only A needed at delivery.
        var recipes = new ArrayList<>(List.of(
                rule("cheap", Map.of("fuel", 2L, "A", 1L), Map.of("M", 1L)),
                rule("dear", Map.of("fuel", 4L, "B", 1L), Map.of("M", 1L)),
                rule("deliver", Map.of("fuel", 2L, "A", 1L, "M", 1L), Map.of("T", 3L)),
                rule("reuse", Map.of("fuel", 2L, "T", 3L), Map.of("M", 1L))));
        for (int i = 0; i < recipes.size(); i++) {
            Collections.rotate(recipes, 1);
            var graph = new GraphCompiler<>(recipes);
            opening(graph, Map.of("fuel", 7L, "A", 1L, "B", 1L), 2, Expect.FUNDED);
            opening(graph, Map.of("fuel", 5L, "A", 1L, "B", 1L), 2, Expect.EXHAUSTED);
        }
    }

    private static void narrowProjection() {
        // The second firing overflows a one-bit byproduct field. The actual
        // inventory can store both units, so count search must remain available.
        var graph = new GraphCompiler<>(List.of(
                rule("make", Map.of("fuel", 1L, "U", 1L), Map.of("X", 1L, "side", 1L)),
                rule("bridge", Map.of("fuel", 1L, "X", 1L), Map.of("W", 1L)),
                rule("deliver", Map.of("fuel", 1L, "W", 1L, "X", 1L), Map.of("T", 1L)),
                rule("back", Map.of("fuel", 1L, "T", 1L), Map.of("X", 1L))));
        var stock = Map.of("fuel", 4L, "U", 2L);
        opening(graph, stock, 1, Expect.OPEN);
        plan(graph, stock, true);
    }

    private static void sharedTool() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new HashMap<>(Map.of("fuel", 43L, "tool", 1L));
        var finish = new HashMap<>(Map.of("fuel", 2L));
        for (int i = 0; i < 10; i++) {
            stock.put("U" + i, 1L);
            finish.put("D" + i, 1L);
            recipes.add(rule("start" + i, Map.of("fuel", 2L, "tool", 1L, "U" + i, 1L), Map.of("P" + i, 1L)));
            recipes.add(rule("end" + i, Map.of("fuel", 2L, "P" + i, 1L), Map.of("D" + i, 1L, "tool", 1L)));
        }
        recipes.add(rule("finish", finish, Map.of("T", 1L)));
        var graph = new GraphCompiler<>(recipes);
        long compilation = opening(graph, stock, 1, Expect.FUNDED);
        plan(graph, stock, false);
        plan(graph, stock, true);
        if (compilation <= 1) throw new AssertionError("missing admission boundary");
        var poor = budget(compilation, 256);
        try (var walk = CapturedStockFrontier.metered(graph, "T", 1, stock, poor)) {
            if (walk != null) throw new AssertionError("admitted without workspace");
        }
        if (poor.reservedBytes() != 0) throw new AssertionError("refused admission leak");
        var shortScan = budget(compilation - 1, 1L << 20);
        try (var ignored = CapturedStockFrontier.metered(graph, "T", 1, stock, shortScan)) {
            throw new AssertionError("admitted incomplete stock index");
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.SEARCH_LIMIT || !shortScan.workRejected()
                    || shortScan.compilationWork() != compilation) throw limit;
        }
        if (shortScan.reservedBytes() != 0) throw new AssertionError("interrupted admission leak");
        var b = budget(compilation, 1L << 20);
        try (var walk = CapturedStockFrontier.metered(graph, "T", 1, stock, b)) {
            if (walk == null || walk.step()) throw new AssertionError("expected continuation");
            b.cancel();
            while (!walk.step()) {}
            throw new AssertionError("missed cancellation");
        } catch (CancellationException expected) {
            if (b.reservedBytes() != 0) throw new AssertionError("cancellation leak");
        }
    }

    private static void meteredDeliveries() {
        // A completed cycle consumes exactly three fuel and recovers the
        // carrier. Delaying the refund cannot make a cheaper delivery.
        var rows = new ArrayList<>(List.of(
                rule("start", Map.of("F", 1L, "tool", 1L), Map.of("loaded", 1L)),
                rule("end", Map.of("F", 2L, "loaded", 1L), Map.of("tool", 1L, "T", 1L)),
                rule("undo", Map.of("F", 1L, "loaded", 1L), Map.of("tool", 1L))));
        for (int count = 1; count <= 7; count++) {
            Collections.rotate(rows, 1);
            var graph = new GraphCompiler<>(rows);
            for (int delta = -1; delta <= 1; delta++) {
                var stock = Map.of("tool", 1L, "F", 3L * count + delta);
                var b = budget(120_000, 1L << 20);
                try (var walk = CapturedStockFrontier.metered(graph, "T", count, stock, b)) {
                    if (walk == null) throw new AssertionError("finite sweep declined");
                    while (!walk.step()) {}
                    if (walk.stockExhausted() != (delta < 0) || !walk.refill().isEmpty())
                        throw new AssertionError("incorrect fuel boundary");
                    if (delta < 0) {
                        if (walk.steps() != null) throw new AssertionError("unpaid prefix");
                    } else replay(Objects.requireNonNull(walk.steps()), graph, stock, count);
                }
                if (b.reservedBytes() != 0) throw new AssertionError("metered sweep leak");
            }
        }
    }

    public static void main(String[] args) {
        meteredDeliveries();
        independentDebits();
        narrowProjection();
        sharedTool();
    }
}
