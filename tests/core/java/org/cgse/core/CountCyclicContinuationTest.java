// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Optional endpoint assembly must preserve the funded forward continuation. */
public final class CountCyclicContinuationTest {
    private static final long MEMORY = 64L << 20;
    private static int checks;

    public static void main(String[] args) {
        for (String exit : List.of("resume", "cancel", "ceiling", "pressure")) endpointMemory(exit);
        for (String exit : List.of("finish", "cancel", "ceiling")) startupOverlay(exit);
        System.out.println("CountCyclicContinuationTest PASS: checks=" + checks);
    }

    // A and its two derivatives compete for the original starter. Both
    // orderings have an executable witness. Refuse the first assembly after
    // it reaches the actual startup guard, not at an assumed pass number.
    private static void endpointMemory(String exit) {
        var demand = new LinkedHashMap<String, Long>();
        demand.put("b", 2L);
        demand.put("c", 2L);
        demand.put("feed", 1L);
        var recipes = List.of(r("left", Map.of("a", 6L), Map.of("b", 3L)),
                r("right", Map.of("a", 5L), Map.of("c", 3L)),
                r("return", demand, Map.of("a", 9L, "goal", 1L)),
                // The exclusion changes the proof domain. A cache hit alone cannot finish this guard.
                r("blocked", Map.of("feed", 1L), Map.of("goal", 1L)));
        var stock = Map.of("a", 15L, "feed", 122L);
        var budget = budget();
        var search = new CountCyclicStockSearch<>(new GraphCompiler<>(recipes), "goal", 61,
                stock, Set.of(), Map.of(), Set.of("blocked"), true, true, budget, System.nanoTime());
        long held = 0;
        try {
            while (search.assembly() == null || search.assembly().startupGuard == null)
                check(!search.step(), "No live startup check for the proposed word");
            long work = budget.searchWork();
            budget.failureDetail("prior detail");
            held = budget.availableBytes();
            budget.reserve(held);
            var active = search.assembly();
            do {
                check(!search.step(), "Order ended while the candidate needed unavailable memory");
            } while (search.assembly() == active);
            check(search.assembly() == null && search.result() == null,
                    "Workspace refusal did not preserve the competing order");
            check(budget.failureDetail().equals("prior detail"), "Optional memory failure replaced request evidence");
            check(budget.searchWork() >= work, "Continuation replenished its account");
            if (!exit.equals("pressure")) { budget.release(held); held = 0; }
            if (interrupt(search, budget, exit)) return;
            finish(search);
            if (exit.equals("pressure")) {
                check(search.result() == null, "An unverified word escaped under memory pressure");
            } else {
                check(search.result() != null, "Preserved endpoint lost a funded witness");
                verify(search.result(), stock);
                check(search.result().patternTimesExact().get("return").equals(BigInteger.valueOf(61)), "Counts changed");
            }
        } finally {
            budget.release(held);
            search.close(); search.close();
            check(budget.reservedBytes() == 0, "Endpoint continuation leaked a workspace");
        }
    }

    private static boolean interrupt(CountCyclicStockSearch<?> search, PlanningBudget budget, String exit) {
        if (exit.equals("cancel")) budget.cancel();
        else if (exit.equals("ceiling")) budget.charge(budget.remainingWork());
        else return false;
        try {
            finish(search);
            throw new AssertionError("Continuation bypassed " + exit);
        } catch (CancellationException stop) {
            if (!exit.equals("cancel")) throw stop;
        } catch (PlanningBudget.Exhausted stop) {
            if (!exit.equals("ceiling") || stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT || !budget.workRejected())
                throw stop;
        }
        check(search.result() == null, "Published an unchecked candidate after " + exit);
        return true;
    }

    private static void startupOverlay(String exit) {
        var recipes = List.of(r("grow", Map.of("seed", 1L, "ore", 1L), Map.of("seed", 9L)),
                r("finish", Map.of("seed", 144L), Map.of("goal", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var stock = Map.of("seed", 144L, "ore", 1L);
        var budget = budget();
        var search = new CountCyclicStockSearch<>(compiler, "goal", 1, stock, Set.of(), Map.of(), Set.of(),
                true, true, budget, System.nanoTime());
        try (var model = RecipeCountModel.create(compiler, "goal", 1, stock, Map.of(), Set.of(), Set.of(), true, budget)) {
            check(model != null, "Missing owner model");
            var originalGoals = Map.copyOf(model.goals);
            var originalRows = List.copyOf(model.constraints);
            try {
                search.borrow(model);
                while (search.assembly() == null || search.assembly().requiredSeeds.isEmpty()) {
                    check(!search.step(), "Startup order stopped before checking the minimum loan");
                    check(search.result() == null, "Accepted an unverified startup debt");
                }
                check(search.assembly().requiredSeeds.equals(Map.of("seed", 1L)), "Startup goal was not the minimum loan");
                if (!interrupt(search, budget, exit)) {
                    finish(search);
                    var plan = search.result();
                    check(plan != null && plan.seeds().getOrDefault("seed", 0L) == 1, "Startup debt was not retained");
                    check(plan.patternTimesExact().get("grow").equals(BigInteger.ONE), "Startup repair overproduced");
                    verify(plan, stock);
                }
            } finally {
                search.close(); search.close();
            }
            check(model.goals.equals(originalGoals) && model.constraints.equals(originalRows),
                    "Startup repair changed its owner's constraints or goals");
        }
        check(budget.reservedBytes() == 0, "Startup repair leaked memory");
        // Reusing the exact compiler after success/cancellation/limits cannot
        // inherit this request's strengthened seed goal.
        var next = budget();
        try (var retry = new CountCyclicStockSearch<>(compiler, "goal", 1, Map.of("seed", 144L), Set.of(), Map.of(),
                Set.of(), false, true, next, System.nanoTime())) {
            finish(retry);
            check(retry.result() != null && retry.result().seeds().isEmpty(), "Startup overlay contaminated the next request");
            verify(retry.result(), Map.of("seed", 144L));
        }
        check(next.reservedBytes() == 0, "Retry leaked memory");
    }

    private static void verify(GraphPlan<String> plan, Map<String, Long> stock) {
        check(plan.status().executable() && plan.missingExact().isEmpty(), "Unfunded candidate escaped");
        var values = new HashMap<String, BigInteger>();
        stock.forEach((key, value) -> values.put(key, BigInteger.valueOf(value)));
        execute(plan.steps(), plan.recipes(), values);
        values.merge(plan.target(), BigInteger.valueOf(plan.amount()).negate(), BigInteger::add);
        check(values.get(plan.target()).signum() >= 0, "Delivery exceeded final inventory");
        plan.seeds().forEach((key, amount) -> check(values.getOrDefault(key, BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) >= 0,
                "Required terminal seed was consumed"));
    }
    private static void execute(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, BigInteger> values) {
        if (step instanceof PlanStep.Sequence s) { for (var child : s.children()) execute(child, recipes, values); }
        else if (step instanceof PlanStep.Repeat r) { for (long i = 0; i < r.times(); i++) execute(r.body(), recipes, values); }
        else {
            var batch = (PlanStep.Batch) step;
            var recipe = recipes.get(batch.recipe());
            for (long i = 0; i < batch.runs(); i++) {
                recipe.inputs().forEach((key, amount) -> {
                    check(values.getOrDefault(key, BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) >= 0, "Unfunded prefix");
                    values.merge(key, BigInteger.valueOf(amount).negate(), BigInteger::add);
                });
                recipe.outputs().forEach((key, amount) -> values.merge(key, BigInteger.valueOf(amount), BigInteger::add));
            }
        }
    }
    private static void finish(CountCyclicStockSearch<?> search) {
        for (int i = 0; !search.step(); i++) check(i < 100000, "Continuation failed to stop");
    }
    private static GraphRecipe<String> r(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 16_000_000, MEMORY, () -> false, System::nanoTime); }
    private static void check(boolean value, String message) { checks++; if (!value) throw new AssertionError(message); }
}
