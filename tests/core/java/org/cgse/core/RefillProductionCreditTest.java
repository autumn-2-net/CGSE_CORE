// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A replacement word need not reproduce the previous word's batch surplus. */
public final class RefillProductionCreditTest {
    private static void check(boolean okay, String reason) { if (!okay) throw new AssertionError(reason); }
    private static GraphRecipe<String> r(String id, long input, long output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw", input)), Map.of("T", output));
    }
    private static void complementaryRoutes() {
        var random = new Random(2992026);
        for (int trial = 0; trial <= 411; trial++) {
            var recipes = new ArrayList<GraphRecipe<String>>(); var stock = new HashMap<String, Long>();
            for (int i = 0; i < 6; i++) stock.put("k" + i, (long) random.nextInt(8));
            for (int i = 0; i < 8; i++) {
                var in = new LinkedHashMap<String, Long>(); var out = new LinkedHashMap<String, Long>();
                for (int j = 0; j < 1 + random.nextInt(2); j++) in.merge("k" + random.nextInt(6), 1L + random.nextInt(3), Long::sum);
                for (int j = 0; j < 1 + random.nextInt(2); j++) out.merge("k" + random.nextInt(6), 1L + random.nextInt(3), Long::sum);
                recipes.add(new GraphRecipe<>("r" + i, "r" + i, in.entrySet().stream()
                        .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out));
            }
            int amount = 1 + random.nextInt(6);
            if (trial != 232 && trial != 411) continue;
            for (var mode : GraphMode.values()) {
                var budget = new PlanningBudget(0, 131072, 16L << 20, () -> false, System::nanoTime);
                var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "k0", amount, stock,
                        Set.of(), Map.of(), true, true, budget, mode);
                try {
                    while (!work.step()) {}
                    var plan = work.result();
                    var expected = trial == 232 ? Map.of("k1", BigInteger.valueOf(4)) :
                            Map.of("k3", BigInteger.valueOf(mode == GraphMode.FULL ? 2 : 8));
                    check(plan.missingExact().equals(expected), "Lost complementary stock/whole-source route: " + trial + " " + mode + " " + plan.missingExact());
                    plan.initialExact().forEach((key, count) -> check(plan.missingExact().getOrDefault(key, BigInteger.ZERO)
                            .equals(count.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L))).max(BigInteger.ZERO)), "Incorrect exact deficit"));
                    check(SequenceSummary.of(plan.steps(), plan.recipes()).delta("k0").compareTo(BigInteger.valueOf(amount)) >= 0,
                            "Stock loan replaced manufacturing");
                    PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(),
                            plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
                } finally { work.close(); }
                check(budget.reservedBytes() == 0, "Complementary route workspace leaked");
            }
        }
    }
    // Exhaust both active raw-input coordinates independently. Replaying
    // a split from the archive must not overwrite the source preference
    // needed by a later decision with exactly the same debt.
    private static void availableParts() {
        var costs = new int[]{2, 3, 1, 2, 2};
        var xs = new int[]{2, 1, 0, 3, 0};
        var ys = new int[]{0, 2, 1, 0, 2};
        var routes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < costs.length; i++) {
            var out = new LinkedHashMap<String, Long>();
            if (xs[i] > 0) out.put("x", (long) xs[i]);
            if (ys[i] > 0) out.put("y", (long) ys[i]);
            routes.add(MissingMaterialExpansionTest.recipe("r" + i, Map.of("a", (long) costs[i]), out));
        }
        routes.add(MissingMaterialExpansionTest.recipe("sink", Map.of("a", 1L, "x", 6L, "y", 6L), Map.of("T", 1L)));
        var stock = Map.of("a", 8L, "x", 2L);
        var needed = new long[]{Long.MAX_VALUE, Long.MAX_VALUE, Long.MAX_VALUE};
        // A seventh firing of any supplier adds no useful output.
        for (int word = 0; word < 7 * 7 * 7 * 7 * 7; word++) {
            int a = 1, x = 0, y = 0, part = word;
            for (int i = 0; i < costs.length; i++, part /= 7) {
                int runs = part % 7;
                a += costs[i] * runs;
                x += xs[i] * runs;
                y += ys[i] * runs;
            }
            if (y >= 6 && x >= 4) {
                int index = Math.max(0, 6 - x);
                needed[index] = Math.min(needed[index], a);
            }
        }
        var optimal = new HashSet<Map<String, Long>>();
        long least = Long.MAX_VALUE;
        for (int i = 0; i < needed.length; i++) {
            if (needed[i] >= least) continue;
            least = needed[i];
            optimal.add(i == 0 ? Map.of("a", least) : Map.of("a", least, "x", (long) i));
        }
        for (int i = 0; i < 4; i++) {
            if (i > 0) Collections.shuffle(routes, new Random(i));
            var b = new PlanningBudget(0, 131072, 16L << 20, () -> false, System::nanoTime);
            var work = new GraphPlanningWork<>(new GraphCompiler<>(routes), "T", 1, stock, false, true, b)
                    .catalysts(CatalystPolicy.MINIMAL);
            try {
                while (!work.step()) { }
                var actual = new HashSet<Map<String, Long>>();
                for (var offer : OpeningLifecycle.options(work.result())) {
                    RefillWordPruningTest.literalVerify(offer, stock, Set.of());
                    actual.add(offer.initial());
                }
                check(actual.containsAll(optimal), "Complementary stock trade " + optimal + " vs " + actual + " order=" + i);
                check(work.result().missing().equals(Map.of("a", least - stock.get("a"))), "Wrong bill");
            } finally { work.close(); }
            check(b.reservedBytes() == 0, "Stock split workspace");
        }
    }
    public static void main(String[] args) {
        availableParts();
        var expensive = r("old", 3, 2); var cheap = r("replacement", 1, 1);
        var recipes = List.of(expensive, cheap); var full = new GraphCompiler<>(recipes);
        for (var mode : GraphMode.values()) {
            var compiler = new GraphCompiler<>(recipes, mode, full.verificationCatalog());
            var initial = Map.of("raw", BigInteger.valueOf(3));
            var original = new GraphPlan<>("T", 1, false, new PlanStep.Batch("old", 1),
                    Map.of("old", expensive), initial, Map.of(), initial, GraphPlan.Result.MISSING_INPUT, 0, 0);
            var budget = new PlanningBudget(0, 131072, 16L << 20, () -> false, System::nanoTime);
            try (var search = new CountSourceMoves<>(compiler, original, Map.of(), Set.of(), Set.of(), true, false, budget, null)) {
                while (!search.step()) {}
                var plan = search.result();
                check(plan.missingExact().equals(Map.of("raw", BigInteger.ONE)), mode + " preserved unnecessary old production: " + plan.missingExact());
                check(SequenceSummary.of(plan.steps(), plan.recipes()).delta("T").equals(BigInteger.ONE), "Replacement exceeds requested production");
                PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(),
                        plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
            }
            check(budget.reservedBytes() == 0, "Source refinement memory leaked");
        }
        complementaryRoutes();
        System.out.println("RefillProductionCreditTest PASS");
    }
}
