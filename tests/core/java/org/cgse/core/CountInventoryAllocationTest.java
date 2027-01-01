// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Raw batches feed two lines. Parts force lot counts and other products force the split. */
public final class CountInventoryAllocationTest {
    private final List<GraphRecipe<String>> recipes = new ArrayList<>();
    private final Map<String, Long> stock = new LinkedHashMap<>();
    private final Map<String, BigInteger> shortfall = new LinkedHashMap<>();

    private CountInventoryAllocationTest(int n, int missing, boolean reverse, boolean spare) {
        var demand = new LinkedHashMap<String, Long>();
        for (int i = 0; i < n; i++) {
            String ore = "ore" + i;
            long cost = 3 + i % 4, lots = 1 + i % 3;
            long left = (2L * i + 1) % (lots + 1);
            long held = lots * cost;
            if (i < missing) {
                shortfall.put(ore, BigInteger.ONE);
                held--;
            }
            stock.put(ore, held + (spare && i % 2 == 1 ? cost : 0));
            String part = "part" + i;
            demand.put(part, 2 * lots);
            for (int side = 0; side < 2; side++) {
                var outputs = new LinkedHashMap<String, Long>();
                outputs.put(part, 2L);
                for (int grade = 0; grade < 3; grade++) {
                    String product = "side" + side + "_" + grade;
                    long yield = 1 + ((i + 5) * (i + grade + 7)) % (5 + 2 * grade);
                    outputs.put(product, yield);
                    demand.merge(product, yield * (side == 0 ? left : lots - left), Long::sum);
                }
                recipes.add(new GraphRecipe<>(ore + "/" + side, "", List.of(new GraphRecipe.Slot<>(ore, cost)), outputs));
            }
        }
        recipes.add(new GraphRecipe<>("finish", "", demand.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), Map.of("unit", 1L)));
        if (reverse) Collections.reverse(recipes);
    }

    private void verify(GraphPlan<String> plan) {
        if (plan == null || plan.status().executable() != shortfall.isEmpty() || !plan.missingExact().equals(shortfall))
            throw new AssertionError("Expected " + shortfall + ", got " + (plan == null ? null : plan.missingExact()));
        var index = new HashMap<String, GraphRecipe<String>>();
        recipes.forEach(r -> index.put(r.id(), r));
        var word = GraphFixtureRegression.summary(plan.steps(), index, new IdentityHashMap<>());
        for (var r : word.need().entrySet()) {
            var held = BigInteger.valueOf(stock.getOrDefault(r.getKey(), 0L));
            if (held.add(shortfall.getOrDefault(r.getKey(), BigInteger.ZERO)).compareTo(r.getValue()) < 0)
                throw new AssertionError("Unfunded prefix for " + r.getKey());
        }
        if (!BigInteger.ONE.equals(word.delta().get("unit"))) throw new AssertionError("Assembly count");
    }

    private void run(boolean preview) {
        var budget = new PlanningBudget(0, 480_000, 32L << 20, () -> false, System::nanoTime);
        try (var trial = new BalanceTrial<>(new GraphCompiler<>(recipes), "unit", 1, stock, Set.of(),
                false, preview, budget, System.nanoTime())) {
            while (!trial.step()) {}
            if (preview || shortfall.isEmpty()) verify(trial.result());
            else if (trial.result() != null) throw new AssertionError("Unpriced bill escaped");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Inventory trial leaked");
    }

    // Changing the producer domain invalidates the common-lot price.
    // The cheaper third choice can fully fund the previously short job.
    private void alternative() {
        var original = recipes.stream().filter(r -> r.id().equals("ore0/0")).findFirst().orElseThrow();
        recipes.add(new GraphRecipe<>("third", "", List.of(new GraphRecipe.Slot<>("ore0", 2L)), original.outputs()));
        shortfall.clear();
        var budget = new PlanningBudget(0, 480_000, 32L << 20, () -> false, System::nanoTime);
        verify(new GraphPlanner<>(new GraphCompiler<>(recipes)).plan("unit", 1, stock, false, true, budget));
        if (budget.reservedBytes() != 0) throw new AssertionError("Alternative leaked");
    }

    private void stop() {
        var budget = new PlanningBudget(0, 480_000, 32L << 20, () -> false, System::nanoTime);
        try (var trial = new BalanceTrial<>(new GraphCompiler<>(recipes), "unit", 1, stock, Set.of(),
                false, true, budget, System.nanoTime())) {
            while (budget.searchWork() < 2000 && !trial.step()) {}
            budget.cancel();
            try {
                trial.step();
                throw new AssertionError("Ignored cancellation");
            } catch (CancellationException expected) { }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Cancelled trial leaked");
    }

    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) {
            for (int missing = 0; missing <= 2; missing++) {
                var order = new CountInventoryAllocationTest(18, missing, reverse, false);
                order.run(true);
                order.run(false);
            }
            new CountInventoryAllocationTest(18, 0, reverse, true).run(true);
            new CountInventoryAllocationTest(3, 1, reverse, false).alternative();
        }
        new CountInventoryAllocationTest(40, 1, false, false).stop();
        System.out.println("Inventory-only, priced and interrupted splits passed");
    }
}
