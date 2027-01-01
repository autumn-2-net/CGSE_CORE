// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** Demand rows may ignore unconsumed surplus. Physical execution must still contain it. */
public final class RegionSurplusRowsTest {
    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 64L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean valid, String detail) {
        if (!valid) throw new AssertionError(detail);
    }

    private static void exercise(int order, int surplus, boolean shortage, boolean preview) {
        // g0 spends one raw and a configuration, emits four X1. g1..g127 run four times
        // each. g128 consumes four X128, returns X0 and makes one goal. All w are sinks.
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 129; i++) {
            var in = new ArrayList<GraphRecipe.Slot<String>>();
            in.add(new GraphRecipe.Slot<>("x" + i, i == 128 ? 4 : 1));
            if (i == 0) {
                in.add(new GraphRecipe.Slot<>("cfg", 1, 1, true));
                in.add(new GraphRecipe.Slot<>("raw", 1));
            }
            var out = new LinkedHashMap<String, Long>();
            out.put("x" + ((i + 1) % 129), i == 0 ? 4L : 1L);
            if (i == 128) out.put("goal", 1L);
            for (int j = i; j < surplus; j += 129) out.put("w" + j, 1L);
            recipes.add(new GraphRecipe<>("g" + i, "g" + i, in, out));
        }
        Collections.shuffle(recipes, new Random(order));
        var stock = new LinkedHashMap<String, Long>();
        stock.put("x0", 1L);
        stock.put("cfg", 1L);
        if (!shortage) stock.put("raw", 1L);
        var budget = budget(45000);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "goal", 1,
                stock, false, true, budget).missingPreview(preview).catalysts(CatalystPolicy.MINIMAL);
        try {
            while (!work.step()) {}
            GraphPlan<String> plan = work.result();
            check(plan.status().executable() == !shortage, "wrong funding " + order + "/" + surplus + "/" + shortage + "/" + preview + " " + plan.status() + " " + budget.diagnostics());
            if (shortage) {
                check(plan.missingExact().equals(Map.of("raw", BigInteger.ONE)), "expected one imported raw");
                stock.put("raw", 1L);
            } else PlanVerifier.verify(plan);
            // Independent forward replay. No recipe may use a later credit.
            replay(plan.steps(), plan.recipes(), stock);
            check(stock.get("goal") == 1 && stock.get("x0") == 1 && stock.get("raw") == 0 && stock.get("cfg") == 0,
                    "final stock");
            for (int j = 0; j < surplus; j++) {
                int from = j % 129;
                check(stock.get("w" + j) == (from == 0 || from == 128 ? 1 : 4), "lost coproduct " + j);
            }
        } finally { work.close(); }
        check(budget.reservedBytes() == 0 && budget.searchWork() <= 45000, "budget");
    }

    private static void replay(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, Long> held) {
        if (step instanceof PlanStep.Sequence seq) {
            for (var child : seq.children()) replay(child, recipes, held);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long n = 0; n < repeat.times(); n++) replay(repeat.body(), recipes, held);
        } else if (step instanceof PlanStep.Batch batch) {
            var recipe = recipes.get(batch.recipe());
            for (long n = 0; n < batch.runs(); n++) {
                recipe.inputs().forEach((k, count) -> check(held.merge(k, -count, Math::addExact) >= 0, "unpaid " + k));
                recipe.outputs().forEach((k, count) -> held.merge(k, count, Math::addExact));
            }
        }
    }

    private static void activeRows() {
        var outputs = new LinkedHashMap<String, Long>();
        var goals = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < 300; i++) outputs.put("k" + i, 1L);
        for (int i = 0; i < 255; i++) goals.put("k" + i, BigInteger.ONE);
        var recipes = List.of(new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), outputs),
                new GraphRecipe<>("use", "use", List.of(new GraphRecipe.Slot<>("k299", 1)), Map.of("w", 1L)));
        var budget = budget(1_000_000);
        try (var model = RegionBoundaryProjectionTest.projected(recipes, goals, Map.of(), Set.of(), budget)) {
            check(model != null && model.rowKeys.size() == 256 && model.rowKeys.contains("k299")
                    && model.rowKeys.containsAll(goals.keySet()), "lost demanded or consumed column");
            check(model.external.equals(Set.of("raw")) && model.keys.containsAll(outputs.keySet()), "synthetic supply");
        }
        goals.put("k256", BigInteger.ONE);
        try (var model = RegionBoundaryProjectionTest.projected(recipes, goals, Map.of(), Set.of(), budget)) {
            check(model != null && model.rowKeys.size() == goals.size() + 1 && model.rowKeys.contains("k299")
                    && model.rowKeys.containsAll(goals.keySet()), "a late positive goal disappeared");
        }
        try (var model = RegionBoundaryProjectionTest.projected(recipes, goals, Map.of(), Set.of("k299"), budget)) {
            check(model != null && model.rowKeys.size() == 256, "external output counted");
        }
        check(budget.reservedBytes() == 0, "leak");
        for (int stop : new int[]{1, 5, 20, 120, 290, 450, 900}) {
            var checks = new AtomicInteger();
            var b = new PlanningBudget(0, 1_000_000, 64L << 20, () -> checks.incrementAndGet() >= stop, System::nanoTime);
            try (var model = RegionBoundaryProjectionTest.projected(recipes, goals, Map.of(), Set.of("k299"), b)) {
                check(model != null, "admitted model");
            } catch (CancellationException expected) {}
            check(b.reservedBytes() == 0, "cancelled region leaked");
        }
    }

    public static void main(String[] args) {
        activeRows();
        for (int order : new int[]{0, 1342}) for (int surplus : new int[]{126, 127, 256}) {
            exercise(order, surplus, false, true);
            exercise(order, surplus, false, false);
            exercise(order, surplus, true, true);
        }
        System.out.println("RegionSurplusRowsTest passed");
    }
}
