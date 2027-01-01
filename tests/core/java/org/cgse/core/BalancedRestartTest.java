// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A scalar inventory balance must respect a lost restart lot without
 * freezing that stock at intermediate steps or inventing a permanent seed. */
public final class BalancedRestartTest {
    private static GraphRecipe<String> rule(String id, Map<String, Long> input, Map<String, Long> output) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        new TreeMap<>(input).forEach((k, n) -> slots.add(new GraphRecipe.Slot<>(k, n, slots.size())));
        return new GraphRecipe<>(id, id, slots, new TreeMap<>(output));
    }

    private static List<GraphRecipe<String>> exchange(long lot) {
        return new ArrayList<>(List.of(
                rule("grow", Map.of("A", 6L, "B", lot), Map.of("B", lot + 1, "W", 1L)),
                rule("exchange", Map.of("B", 1L), Map.of("X", 5L, "Y", 2L)),
                rule("market", Map.of("A", 2L), Map.of("X", 2L)),
                rule("buy", Map.of("X", 7L, "Y", 1L, "W", 1L), Map.of("G", 1L))));
    }

    private static void replay(PlanStep word, Map<String, GraphRecipe<String>> rules,
                               Map<String, Long> stock, Set<String> external) {
        if (word instanceof PlanStep.Batch b) {
            var rule = Objects.requireNonNull(rules.get(b.recipe()));
            for (long i = 0; i < b.runs(); i++) {
                rule.inputs().forEach((key, q) -> {
                    if (!external.contains(key) && stock.merge(key, -q, Math::addExact) < 0)
                        throw new AssertionError("premature use " + key);
                });
                rule.outputs().forEach((key, q) -> stock.merge(key, q, Math::addExact));
            }
        } else if (word instanceof PlanStep.Sequence s) {
            for (var child : s.children()) replay(child, rules, stock, external);
        } else if (word instanceof PlanStep.Repeat r) {
            for (long i = 0; i < r.times(); i++) replay(r.body(), rules, stock, external);
        }
    }

    private static void check(PlanningScheduler scheduler, List<GraphRecipe<String>> list, long count,
                              Map<String, Long> input, Set<String> external, boolean preserve,
                              long missing, long retained) throws Exception {
        var budget = new PlanningBudget(0, 128_000, 128_000, 8192, 32L << 20, () -> false, System::nanoTime);
        var request = new RequestPlanningWork<>(new GraphCompiler<>(list), "G", count, input, external,
                null, preserve, false, "REPORT_MISSING_ITEMS", new CatalystPolicy(4096, 1024),
                true, false, budget, () -> false, ignored -> {});
        try {
            var plan = scheduler.submit(request, budget).get(10, TimeUnit.SECONDS);
            if (request.fallbackMode() || plan.status().executable() != (missing == 0) || plan.preserveSeeds() != preserve ||
                    !plan.missingExact().equals(missing == 0 ? Map.of() : Map.of("A", BigInteger.valueOf(missing))))
                throw new AssertionError("bill " + plan.status() + " " + plan.missingExact());
            var paid = new GraphPlan<>("G", count, preserve, plan.steps(), plan.recipes(),
                    plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
            var original = new HashMap<String, GraphRecipe<String>>();
            for (var recipe : list) original.put(recipe.id(), recipe);
            var stock = new HashMap<>(input);
            stock.merge("A", missing, Math::addExact);
            replay(paid.steps(), original, stock, external);
            // The guard may leave the last L for a later restart.
            if (stock.getOrDefault("L", 0L) > 0 && stock.getOrDefault("B", 0L) < retained)
                replay(new PlanStep.Batch("settle", 1), original, stock, external);
            if (stock.getOrDefault("G", 0L) < count || stock.getOrDefault("B", 0L) < retained)
                throw new AssertionError("remaining " + stock);
        } finally {
            request.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("lease");
    }

    public static void main(String[] args) throws Exception {
        try (var scheduler = new PlanningScheduler(1, 16, 64, 2_000_000L)) {
            for (long q : new long[]{1, 2}) {
                var rules = exchange(q);
                if (q == 2) Collections.reverse(rules);
                var stock = Map.of("A", 23L, "B", q);
                // W forces >= 3 growths. With the sole first lot retained, 3
                // growths buy 15 X, leaving 3 market lots. >= 4 cost 24 too.
                check(scheduler, rules, 3, stock, Set.of(), true, 1, q);
                check(scheduler, rules, 3, stock, Set.of(), false, 0, 0);
            }
            // C can be manufactured as well as emitted. If replenished
            // externally, C cannot certify a finite B/C conversion pool.
            var mixed = exchange(1);
            mixed.set(0, rule("grow", Map.of("A", 6L, "B", 1L, "C", 2L), Map.of("B", 2L, "W", 1L)));
            mixed.add(rule("toC", Map.of("B", 1L), Map.of("C", 1L)));
            check(scheduler, mixed, 3, Map.of("A", 23L, "B", 1L, "C", 6L), Set.of(), true, 0, 0);
            check(scheduler, mixed, 3, Map.of("A", 23L, "B", 1L), Set.of("C"), true, 1, 1);
            check(scheduler, mixed, 3, Map.of("A", 24L, "B", 1L), Set.of("C"), true, 0, 1);
            check(scheduler, mixed, 3, Map.of("A", 23L, "B", 1L), Set.of("C"), false, 0, 0);

            // The loan temporarily spends every B. Its first repayment
            // becomes possible only after delivering the first product.
            var loan = List.of(
                    rule("grow", Map.of("A", 3L, "B", 2L), Map.of("B", 3L, "W", 1L)),
                    rule("loan", Map.of("B", 3L), Map.of("X", 5L, "Y", 1L)),
                    rule("close", Map.of("X", 5L, "Y", 1L, "W", 1L), Map.of("G", 1L, "L", 1L)),
                    rule("settle", Map.of("L", 1L), Map.of("B", 2L)));
            check(scheduler, loan, 2, Map.of("A", 6L, "B", 2L), Set.of(), true, 0, 2);
        }
    }
}
