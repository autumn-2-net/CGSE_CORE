// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Check the admission bound against the actual fresh verification it describes. */
public final class ReplayMinimumWorkTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make", List.of(
            new GraphRecipe.Slot<>("ore", 1), new GraphRecipe.Slot<>("tool", 1)),
            Map.of("out", 1L, "tool", 1L));
    private static final Map<String, Long> SEEDS = Map.of("tool", 1L);

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 10_000, 10_000, 0, 1L << 24, () -> false, System::nanoTime);
    }

    private static void verify(PlanStep steps, long runs, boolean leading) {
        // A wide auxiliary binding must not inflate the observed prefix.
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (int i = 0; i < 100; i++) slots.add(new GraphRecipe.Slot<>("unused" + i, 1));
        var dormant = new GraphRecipe<>("dummy", "dummy", slots, Map.of("waste", 1L));
        var recipes = Map.of("dummy", dormant, "make", MAKE);
        var stock = Map.of("ore", runs, "tool", 1L);
        var plan = new GraphPlan<>("out", runs, false, steps, recipes, stock, SEEDS, Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);

        var lookup = budget();
        var delivery = new PlanVerification.DeliveryMinimum(plan);
        long empty = delivery.work();
        while (true) {
            long mark = lookup.serviceTicks();
            boolean done = delivery.step(lookup);
            check(lookup.serviceTicks() - mark == PlanningBudget.Operation.SCAN.ticks, "walked multiple nodes");
            if (done) break;
        }
        check(lookup.searchWork() == 0 && lookup.compilationWork() == 0 &&
                (delivery.work() > empty) == leading, "dormant or missing prefix");
        var physical = budget();
        try (var verifier = PlanVerification.delivery(plan, physical, true)) {
            while (!verifier.step()) {}
        }
        check(physical.searchWork() >= delivery.work() && physical.reservedBytes() == 0, "overpriced delivery");

        var paid = budget();
        var compiler = new GraphCompiler<>(List.of(dormant, MAKE));
        try (var replay = new PlanReuseVerification<>(plan, compiler, "out", runs, stock, Set.of(), SEEDS,
                false, true, paid, System.nanoTime())) {
            while (!replay.step()) {}
            check(replay.result() != null, paid.diagnostics());
            PlanVerifier.verifyRuntimeInventory(replay.result());
        }
        long minimum = PlanReuseVerification.minimumWork(plan, SEEDS, delivery);
        check(minimum <= paid.searchWork() && paid.reservedBytes() == 0, "overpriced replay");
    }

    public static void main(String[] args) {
        var batch = new PlanStep.Batch("make", 1);
        verify(batch, 1, true);
        verify(new PlanStep.Batch("make", 100), 100, true);
        verify(new PlanStep.Repeat(batch, 3), 3, true);
        verify(new PlanStep.Sequence(List.of(batch, batch)), 2, true);
        verify(new PlanStep.Sequence(List.of(new PlanStep.Repeat(batch, 0), batch)), 1, false);
        verify(new PlanStep.Sequence(List.of(new PlanStep.Batch("dummy", 0), batch)), 1, false);
        verify(new PlanStep.Sequence(List.of(new PlanStep.Sequence(List.of()), batch)), 1, false);
        PlanStep deep = batch;
        for (int i = 0; i < 256; i++) deep = new PlanStep.Sequence(List.of(deep));
        verify(deep, 1, true);
        System.out.println("ReplayMinimumWorkTest: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
