// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.*;

/** Runtime pushes can share a configuration debit. A serial witness cannot rely on grouping. */
public final class IncumbentOrderTest {
    public static void main(String[] args) {
        for (boolean configuration : new boolean[]{true, false})
            for (boolean reverse : new boolean[]{true, false})
                for (boolean paid : new boolean[]{false, true})
                    for (boolean regional : new boolean[]{false, true}) check(configuration, reverse, paid, regional);
    }

    private static void check(boolean configuration, boolean reverse, boolean funded, boolean regional) {
        var press = new GraphRecipe<>("press", "press", List.of(
                new GraphRecipe.Slot<>("tool", 1, 0, configuration, false), new GraphRecipe.Slot<>("ore", 1)),
                Map.of("P", 1L));
        var finish = new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("P", 1)), Map.of("T", 1L));
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var r : reverse ? List.of(finish, press) : List.of(press, finish)) catalog.put(r.id(), r);
        var plan = new PlanStep.Sequence(List.of(new PlanStep.Batch("press", 3), new PlanStep.Batch("finish", 3)));
        if (press.dispatchInputs(3).get("tool") != (configuration ? 1L : 3L))
            throw new AssertionError("Physical debit");
        var stock = Map.of("tool", funded ? valueOf(3) : ONE, "ore", valueOf(3));
        var paid = PlanVerifier.initialExact(plan, catalog, "T", 3, Map.of());
        var incumbent = new GraphPlan<>("T", 3, false, plan, catalog, paid, Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(incumbent);
        if (reverse) incumbent.patternTimesExact();
        var budget = new PlanningBudget(0, 100_000, 8L << 20, () -> false, System::nanoTime);
        var goals = Map.of("T", valueOf(3));
        try (var order = regional
                ? new IncumbentOrder<>(plan, catalog, stock, goals, Set.of(), GraphMode.FULL, budget)
                : new IncumbentOrder<>(incumbent, stock, goals, Set.of(), GraphMode.FULL, budget)) {
            while (!order.step()) {}
            var word = order.word();
            if ((word != null) != funded) throw new AssertionError("Wrong serial budget: " + stock);
            if (word == null) return;
            var actual = PlanVerifier.initialExact(word, catalog, "T", 3, Map.of());
            if (!actual.equals(stock)) throw new AssertionError("Wrong opening " + actual);
            var checked = new GraphPlan<>("T", 3, false, word, catalog, actual, Map.of(), Map.of(),
                    GraphPlan.Result.FEASIBLE, 0, 0);
            if (!checked.patternTimesExact().equals(incumbent.patternTimesExact())) throw new AssertionError("Count change");
            PlanVerifier.verify(checked);
            PlanVerifier.verifyRuntimeInventory(checked);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Fixed-order workspace leaked");
        }
    }
}
