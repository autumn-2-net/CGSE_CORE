// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A checked startup remains visible across slices while an alternative is being priced. */
public final class OpeningArchiveTest {
    private static GraphRecipe<String> row(String id, String from, String to, long units) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1, 0)), Map.of(to, units));
    }

    private static final Map<String, BigInteger> START = Map.of("R", BigInteger.ONE, "B", BigInteger.ONE);

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock) {
        var paid = new GraphPlan<>("T", 1, true, plan.steps(), plan.recipes(), plan.initialExact(), plan.seeds(),
                Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
        paid.initialExact().forEach((key, need) -> {
            var have = BigInteger.valueOf(stock.getOrDefault(key, 0L)).add(
                    plan.missingExact().getOrDefault(key, BigInteger.ZERO));
            if (need.compareTo(have) > 0) throw new AssertionError("Missing " + key);
        });
    }

    private static void run(boolean interrupt) {
        int amount = 1;
        var entry = new GraphRecipe<>("goal", "goal", List.of(new GraphRecipe.Slot<>("R", 36, 0),
                new GraphRecipe.Slot<>("B", 60, 1), new GraphRecipe.Slot<>("raw", 1, 2)), Map.of("T", 22L));
        var compiler = new GraphCompiler<>(List.of(entry,
                row("feedX", "T", "X", 1), row("left", "X", "R", 9),
                row("feedY", "T", "Y", 1), row("right", "Y", "B", 10)));
        var stock = Map.of("R", 26L, "X", 1L, "B", 59L, "raw", 1000L);
        var word = new PlanStep.Batch("goal", 1);
        var recipes = Map.of("goal", entry);
        var initial = PlanVerifier.initialExact(word, recipes, "T", amount, Map.of());
        var direct = new GraphPlan<>("T", amount, true, word, recipes, initial, Map.of(),
                Map.of("R", 10, "B", 1), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var budget = new PlanningBudget(0, 1 << 18, () -> false);
        try (var order = new RefillProducerOrder<>(compiler, direct.missingExact().keySet(), Set.of(), Set.of(), budget)) {
            while (!order.step()) { }
            try (var search = new RefillPlanningSearch<>(compiler, direct, order, stock, Set.of(), Set.of(),
                    true, false, budget).retainTrades(true)) {
                // Before T, only left can add R. Pay one R and one B,
                // use the sole X, run goal, and return enough T to refill
                // the startup stock. A loan of T is a different valid word.
                GraphPlan<String> previous = null;
                boolean appeared = false, compared = false;
                for (boolean done = false; !done; ) {
                    done = search.step();
                    var next = search.publication();
                    if (previous == next) continue;
                    previous = next;
                    verify(next, stock);
                    boolean present = START.equals(next.missingExact());
                    boolean trade = next.missingExact().size() == 1;
                    for (var other : next.alternatives()) {
                        verify(other, stock);
                        present |= START.equals(other.missingExact());
                        trade |= other.missingExact().size() == 1;
                    }
                    if (appeared && !present) throw new AssertionError("Paid startup vanished");
                    appeared |= present;
                    if (appeared && !search.checkedOptions(next)) throw new AssertionError("Unpaid option");
                    if (appeared && trade) {
                        compared = true;
                        if (interrupt) return;
                    }
                }
                if (!compared) throw new AssertionError("The two valid startup choices did not coexist");
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError();
        }
    }
    public static void main(String[] args) {
        run(true);
        run(false);
    }
}
