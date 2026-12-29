// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicLong;

/** Repair competing fuel credits with joint integer decisions, then replay real recipes. */
public final class CountRecoveryAllocationTest {
    public static void main(String[] args) {
        for (int order = 0; order < 8; order++) for (long fuel : new long[] {9, 0, 9}) run(order, fuel);
        for (int routes : new int[]{1, 67}) independentAccounts(routes);
        System.out.println("Recovery allocation: joint source/burn repair, exact prefix verification, permutations and stock changes passed");
    }

    private static void independentAccounts(int routes) {
        var stock = new LinkedHashMap<String, Long>();
        var consume = new LinkedHashMap<String, Long>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < routes; i++) {
            String cat = "c" + i, raw = "u" + i, fuel = "f" + i, product = "p" + i;
            stock.put(cat, 1L);
            stock.put(raw, 1L);
            stock.put(fuel, 1L);
            consume.put(product, 1L);
            recipes.add(CountChainScheduleTest.recipe("return" + i, Map.of(cat, 1L, raw, 1L, fuel, 1L), Map.of(cat, 1L, product, 1L)));
            recipes.add(CountChainScheduleTest.recipe("burn" + i, Map.of(cat, 1L, raw, 1L), Map.of(product, 1L)));
        }
        recipes.add(CountChainScheduleTest.recipe("deliver", consume, Map.of("G", 1L)));
        var budget = CountChainScheduleTest.budget(() -> false);
        var retained = new AtomicLong();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("G", BigInteger.ONE), stock, Set.of(), budget)) {
            var allocation = CountRecoveryFuel.compile(model, recipes, budget);
            CountChainScheduleTest.check(allocation != null, "missing disjoint fuel accounts");
            var free = new LinkedHashMap<String, GraphRecipe<String>>();
            allocation.recipes().forEach(r -> free.put(r.id(), r));
            var steps = new ArrayList<PlanStep>();
            free.keySet().stream().filter(id -> !id.equals("deliver")).forEach(id -> steps.add(new PlanStep.Batch(id, 1)));
            steps.add(new PlanStep.Batch("deliver", 1));
            var plan = new GraphPlan<>("G", 1, false, new PlanStep.Sequence(steps), free, stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            long pressure = budget.availableBytes();
            budget.reserve(pressure);
            try (var work = allocation.repair(plan, retained::addAndGet)) {
                while (!work.step()) {}
                CountChainScheduleTest.check(work.result() == null, "joint workspace unavailable");
            } finally { budget.release(pressure); }
            try (var work = allocation.repair(plan, retained::addAndGet)) {
                while (!work.step()) {}
                CountChainScheduleTest.check(work.result() != null, "independent accounts rejected");
                Map<String, GraphRecipe<String>> real = new LinkedHashMap<>();
                recipes.forEach(recipe -> real.put(recipe.id(), recipe));
                var repaired = new GraphPlan<>("G", 1, false, work.result(), real, stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                PlanVerifier.verify(repaired);
                PlanVerifier.verifyRuntimeInventory(repaired);
            }
        } finally { budget.release(retained.get()); }
        CountChainScheduleTest.check(budget.reservedBytes() == 0, "independent account workspace leaked");
    }

    private static void run(int order, long fuel) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 4; i++) {
            String raw = i < 2 ? "U" : "V", product = i < 2 ? "X" : "Y", f = "F" + (i % 2);
            long cost = i == 0 || i == 3 ? 2 : 1;
            recipes.add(CountChainScheduleTest.recipe("r" + i, Map.of("C", 1L, raw, 1L, f, cost), Map.of("C", 1L, product, 1L)));
            recipes.add(CountChainScheduleTest.recipe("b" + i, Map.of("C", 1L, raw, 1L), Map.of(product, 1L)));
        }
        recipes.add(CountChainScheduleTest.recipe("deliver", Map.of("X", 10L, "Y", 10L), Map.of("G", 1L)));
        Collections.shuffle(recipes, new Random(5913 + order));
        var stock = Map.of("C", 2L, "U", 10L, "V", 10L, "F0", fuel, "F1", fuel);
        var budget = CountChainScheduleTest.budget(() -> false);
        var retained = new AtomicLong();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("G", BigInteger.ONE), stock, Set.of(), budget)) {
            var allocation = CountRecoveryFuel.compile(model, recipes, budget);
            CountChainScheduleTest.check(allocation != null, "isolated account view missed");
            Map<String, GraphRecipe<String>> free = new LinkedHashMap<>();
            allocation.recipes().forEach(r -> free.put(r.id(), r));
            var steps = free.values().stream().map(r -> (PlanStep) new PlanStep.Batch(r.id(), r.id().equals("deliver") ? 1 : 5)).toList();
            // This deliberately optimistic count proposal overspends both fuel
            // accounts. The repair must change source choices, not invent fuel.
            var candidate = new GraphPlan<>("G", 1, false, new PlanStep.Sequence(steps), free, stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            try (var fixed = allocation.fixed(candidate, retained::addAndGet)) {
                while (!fixed.step()) {}
                CountChainScheduleTest.check(fixed.result() == null, "fixture stopped testing failed credits");
            }
            long baseline = budget.reservedBytes();
            try (var cancelled = allocation.repair(candidate, retained::addAndGet)) {
                CountChainScheduleTest.check(!cancelled.step() && cancelled.result() == null, "joint allocation did not yield");
            }
            CountChainScheduleTest.check(budget.reservedBytes() == baseline, "abandoned allocation leaked");
            PlanStep repaired;
            try (var work = allocation.repair(candidate, retained::addAndGet)) {
                while (!work.step()) {}
                repaired = work.result();
            }
            if (fuel == 0) CountChainScheduleTest.check(repaired == null, "unfunded repair accepted");
            else {
                CountChainScheduleTest.check(repaired != null, "joint repair missed cheap alternatives");
                Map<String, GraphRecipe<String>> real = new LinkedHashMap<>(); recipes.forEach(r -> real.put(r.id(), r));
                var proof = GraphFixtureRegression.summary(repaired, real, new IdentityHashMap<>());
                for (var term : proof.need().entrySet()) CountChainScheduleTest.check(term.getValue().compareTo(BigInteger.valueOf(stock.getOrDefault(term.getKey(), 0L))) <= 0, "unfunded repaired prefix");
                CountChainScheduleTest.check(proof.delta().get("G").equals(BigInteger.ONE), "repair lost target");
                var plan = new GraphPlan<>("G", 1, false, repaired, real, stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                PlanVerifier.verify(plan); PlanVerifier.verifyRuntimeInventory(plan);
            }
        } finally { budget.release(retained.get()); }
        CountChainScheduleTest.check(budget.reservedBytes() == 0, "repair leaked memory");
    }
}
