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
        for (int first = 0; first < 3; first++) for (int second = 0; second < 3; second++)
            if (first != second) isolatedSeeds(first, second, 3 - first - second);
        System.out.println("Recovery allocation: joint source/burn repair, exact prefix verification, permutations and stock changes passed");
    }

    static CountRecoveryFuel<String> compile(RecipeCountModel<String> model, List<GraphRecipe<String>> programs,
                                             PlanningBudget budget) {
        try (var build = new CountFuelCompilation<>(model, programs, budget)) {
            CountFrontierChecks.finish(budget, 1, build::step);
            return build.take();
        }
    }

    /** The two cheap returns have the same material delta. Only one can start. */
    private static void isolatedSeeds(int... order) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i : order) {
            var inputs = new LinkedHashMap<String, Long>();
            long catalyst = i == 1 ? 2L : 1L;
            inputs.put("raw", 1L); inputs.put("c" + i, catalyst); inputs.put("fuel", i == 2 ? 5L : 1L);
            recipes.add(CountChainScheduleTest.recipe("ret" + i, inputs, Map.of("c" + i, catalyst, "g", 1L)));
            inputs.remove("fuel");
            recipes.add(CountChainScheduleTest.recipe("burn" + i, inputs, Map.of("g", 1L)));
        }
        var stock = Map.of("raw", 1L, "fuel", 1L, "c1", 2L, "c2", 1L);
        var seeds = Map.of("c1", 1L, "c2", 1L);
        var goals = Map.of("g", BigInteger.ONE, "c1", BigInteger.ONE, "c2", BigInteger.ONE);
        var budget = CountChainScheduleTest.budget(() -> false);
        var retained = new AtomicLong();
        try (var model = RecipeCountModel.forShell(recipes, goals, stock, Set.of(), budget);
             var fuel = compile(model, recipes, budget)) {
            var free = new LinkedHashMap<String, GraphRecipe<String>>();
            fuel.recipes().forEach(row -> free.put(row.id(), row));
            var expensive = free.values().stream().filter(row -> row.inputs().containsKey("c2")).findFirst().orElseThrow();
            var candidate = new GraphPlan<>("g", 1, false, new PlanStep.Batch(expensive.id(), 1), free, stock,
                    seeds, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(candidate);
            try (var fixed = fuel.fixed(candidate, retained::addAndGet)) {
                while (!fixed.step()) {}
                CountChainScheduleTest.check(fixed.result() == null, "Expensive proposal consumed protected catalyst");
            }
            var real = new LinkedHashMap<String, GraphRecipe<String>>();
            recipes.forEach(row -> real.put(row.id(), row));
            var entry = Map.of("raw", 1L, "fuel", 1L, "c0", 1L, "c1", 1L, "c2", 1L);
            for (var opening : List.of(stock, entry, stock)) {
                fuel.initialStock(opening);
                try (var repair = fuel.repair(candidate, retained::addAndGet)) {
                    while (!repair.step()) {}
                    CountChainScheduleTest.check(repair.result() != null, "Missing funded return " + Arrays.toString(order));
                    var result = new GraphPlan<>("g", 1, false, repair.result(), real, opening,
                            seeds, Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                    PlanVerifier.verify(result);
                    PlanVerifier.verifyRuntimeInventory(result);
                    var used = result.patternTimes();
                    CountChainScheduleTest.check(opening == stock ? used.equals(Map.of("ret1", 1L)) :
                            used.containsKey("ret0") || used.containsKey("burn0"), "Wrong startup choice");
                }
            }
        } finally { budget.release(retained.get()); }
        for (String supplied : List.of("fuel", "c" + order[0])) {
            var pair = recipes.subList(0, 2);
            try (var model = RecipeCountModel.forShell(pair, goals, stock, Set.of(supplied), budget);
                 var fuel = compile(model, pair, budget)) {
                CountChainScheduleTest.check(fuel == null,
                        "External supply treated as a private account");
            }
        }
        CountChainScheduleTest.check(budget.reservedBytes() == 0, "Isolated seed repair leaked");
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
        try (var model = RecipeCountModel.forShell(recipes, Map.of("G", BigInteger.ONE), stock, Set.of(), budget);
             var allocation = compile(model, recipes, budget)) {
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
        try (var model = RecipeCountModel.forShell(recipes, Map.of("G", BigInteger.ONE), stock, Set.of(), budget);
             var allocation = compile(model, recipes, budget)) {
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
