// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** A local search may end between finding a firing word and checking it. */
public final class CyclicAssemblyTurnTest {
    private static final long LOT = 8_796_093_025_030L;
    private static final long MEMORY = 64L << 20;

    private static GraphRecipe<String> convert(String id, String key, String product, long amount) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1, 0)), Map.of(product, amount));
    }

    private static GraphCompiler<String> network() {
        var goal = new GraphRecipe<>("goal", "goal", List.of(
                new GraphRecipe.Slot<>("R", 90, 0), new GraphRecipe.Slot<>("B", 33, 1),
                new GraphRecipe.Slot<>("raw", 1, 2), new GraphRecipe.Slot<>("tool", 1, 3, true, true)),
                Map.of("T", 37L, "tool", 1L));
        return new GraphCompiler<>(List.of(convert("left", "X", "R", 10), convert("second", "T", "Y", 1),
                goal, convert("right", "Y", "B", 11), convert("feedback", "T", "X", 1)));
    }

    private static Map<String, Long> stock(long rods) {
        return Map.of("R", rods, "B", 33L, "X", 1L, "raw", Long.MAX_VALUE, "tool", 1L);
    }

    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static void replay(GraphPlan<String> plan, long rods) {
        var paid = plan.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
        check(paid.target().equals("T") && paid.amount() == LOT && paid.preserveSeeds());
        var stock = stock(rods);
        paid.initialExact().forEach((key, value) -> check(value.compareTo(
                BigInteger.valueOf(stock.getOrDefault(key, 0L)).add(
                        plan.missingExact().getOrDefault(key, BigInteger.ZERO))) <= 0));
    }

    private static void boundary(boolean cancel) {
        var budget = new PlanningBudget(0, 1_000_000, MEMORY, () -> false, System::nanoTime);
        try (var trial = new CountCyclicStockSearch<>(network(), "T", LOT, stock(80), Set.of(),
                Map.of(), Set.of(), true, true, budget, System.nanoTime())) {
            var queue = new AnytimeQueue(budget);
            queue.add(trial);
            try (var turn = queue.select().begin()) {
                do {
                    if (trial.step()) break;
                } while (!turn.yielded());
            }
            if (trial.result() == null && cancel) {
                budget.cancel();
                try {
                    while (!trial.step()) {}
                    throw new AssertionError("cancelled trial dispatched");
                } catch (java.util.concurrent.CancellationException expected) {
                    check(trial.result() == null);
                }
            } else {
                while (!trial.step()) {}
                check(trial.result() != null && trial.result().status().executable());
                replay(trial.result(), 80);
            }
        }
        check(budget.reservedBytes() == 0);
    }

    private static void delivery() throws Exception {
        // Before the first T, R + 10X <= 89. One extra R suffices.
        // Convert X, then each round pays 12 of 37 T to restore both inputs.
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        for (var row : network().catalog()) {
            var inputs = new ArrayList<CapturedRecipe.Input<String>>();
            for (var slot : row.slots()) {
                var debit = new CapturedRecipe.Amount<>(slot.key(), slot.amount());
                var choice = new CapturedRecipe.Candidate<>(debit, null, slot.configuration(), slot.reusable());
                inputs.add(new CapturedRecipe.Input<>(1, List.of(choice), CapturedRecipe.InputMode.INDIVISIBLE));
            }
            var outputs = row.executionOutputs().entrySet().stream()
                    .map(e -> new CapturedRecipe.Amount<>(e.getKey(), e.getValue())).toList();
            entries.add(new CapturedCatalog.Entry<>(row.id(), row.binding(),
                    new CapturedRecipe<>(inputs, outputs, true, false)));
        }
        var catalog = new CapturedCatalog<>(entries, true);
        var memory = new PlanningMemory(MEMORY);
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, MEMORY,
                () -> false, System::nanoTime).memory(memory);
        try (var scheduler = new PlanningScheduler(1, 96, 4096, 2_000_000L)) {
            var request = new RequestPlanningWork<>(null, catalog, "T", LOT, stock(79),
                    Set.of(), null, true, false, "REPORT_MISSING_ITEMS",
                    new CatalystPolicy(4096, 64), true, false, budget, () -> false, ignored -> { });
            try {
                var plan = scheduler.submit(request, budget).get(30, TimeUnit.SECONDS);
                var options = new ArrayList<>(plan.alternatives());
                options.add(plan);
                check(!plan.status().executable());
                for (var option : options) replay(option, 79);
                check(options.stream().anyMatch(p -> p.missingExact().equals(Map.of("R", BigInteger.ONE))));
            } finally {
                request.close();
                check(memory.used() == 0 && budget.reservedBytes() == 0);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        delivery();
        boundary(false);
        boundary(true);
    }
}
