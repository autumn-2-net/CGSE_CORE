// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from CountStrategyChecks-929511a70e75. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

public final class CountStrategyChecks {
    static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    // Here every recipe has disjoint input and output keys. The holding at
    // any fixed position inside a repeated word is affine in the copy index.
    // Inspecting the first and last copies checks the least holding, even at Long.MAX_VALUE.
    private static void replay(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, BigInteger> held) {
        if (step instanceof PlanStep.Batch batch) {
            var recipe = recipes.get(batch.recipe());
            check(recipe != null, "unknown recipe " + batch.recipe());
            var n = valueOf(batch.runs());
            recipe.inputs().forEach((k, amount) -> {
                var rest = held.merge(k, valueOf(amount).multiply(n).negate(), BigInteger::add);
                check(rest.signum() >= 0, "unfunded " + batch.recipe() + " needs " + k);
            });
            recipe.outputs().forEach((k, amount) -> held.merge(k, valueOf(amount).multiply(n), BigInteger::add));
        } else if (step instanceof PlanStep.Sequence sequence) {
            for (var child : sequence.children()) replay(child, recipes, held);
        } else if (step instanceof PlanStep.Repeat repeat && repeat.times() > 0) {
            var before = Map.copyOf(held);
            replay(repeat.body(), recipes, held);
            if (repeat.times() == 1) return;
            held.replaceAll((k, amount) -> amount.add(amount.subtract(before.getOrDefault(k, ZERO))
                    .multiply(valueOf(repeat.times() - 2))));
            replay(repeat.body(), recipes, held);
        }
    }

    private static GraphPlan<String> solve(String name, List<GraphRecipe<String>> recipes, String target, long amount,
                                           Map<String, Long> stock, Map<String, Long> seeds, boolean feasible) {
        var budget = new PlanningBudget(0, 10_000_000, 128L << 20, () -> false, System::nanoTime);
        GraphPlan<String> plan;
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(recipes), target, amount, stock, seeds,
                Set.of(), Set.of(), true, true, budget, System.nanoTime())) {
            while (!search.step()) {}
            plan = search.result();
            check((plan != null) == feasible, name + " unexpected plan");
            check(search.infeasible() == !feasible, name + " missing or invalid impossibility proof");
        }
        if (plan != null) {
            check(plan.status().executable() && plan.missingExact().isEmpty(), name + " conditional bill");
            check(target.equals(plan.target()) && amount == plan.amount(), name + " changed order");
            var held = new LinkedHashMap<String, BigInteger>();
            plan.initialExact().forEach((k, n) -> {
                check(n.signum() >= 0 && n.compareTo(valueOf(stock.getOrDefault(k, 0L))) <= 0,
                        name + " unfunded input " + k);
                held.put(k, n);
            });
            var catalog = new HashMap<String, GraphRecipe<String>>();
            for (var r : recipes) catalog.put(r.id(), r);
            replay(plan.steps(), catalog, held);
            check(held.getOrDefault(target, ZERO).compareTo(valueOf(amount)) >= 0, name + " short output");
            seeds.forEach((k, n) -> check(held.getOrDefault(k, ZERO).compareTo(valueOf(n)) >= 0, name + " seed " + k));
            try (var verify = new PlanVerification<>(plan, budget)) {
                while (!verify.step()) {}
            }
        }
        check(budget.reservedBytes() == 0, name + " search workspace leaked");
        System.out.printf("COUNT %s feasible=%s work=%d%n", name, feasible, budget.nodes());
        return plan;
    }

    public static void main(String[] args) {
        solve("fractional-rounded", List.of(r("r", Map.of("A", 3L), Map.of("B", 2L))),
                "B", 5, Map.of("A", 9L), Map.of(), true);
        solve("integer-only-impossible", List.of(r("r1", Map.of("A", 2L), Map.of("B", 3L)),
                r("r2", Map.of("A", 2L), Map.of("B", 2L))), "B", 4, Map.of("A", 3L), Map.of(), false);
        for (long amount : new long[]{1, Long.MAX_VALUE}) {
            var recipes = List.of(r("ab", Map.of("A", 1L), Map.of("B", 1L)),
                    r("ba", Map.of("B", 1L), Map.of("A", 1L, "P", 1L)),
                    r("lend", Map.of("S", 1L), Map.of("A", 1L)), r("repay", Map.of("A", 1L), Map.of("S", 1L)));
            var plan = solve("loan-" + amount, recipes, "P", amount, Map.of("S", 1L), Map.of("S", 1L), true);
            check(ONE.equals(plan.patternTimesExact().get("lend")), "loan omitted");
            check(ONE.equals(plan.patternTimesExact().get("repay")), "loan not repaid");
        }
        var thresholds = List.of(r("ab", Map.of("A", 2L), Map.of("B", 2L)),
                r("ba", Map.of("B", 2L), Map.of("A", 2L, "P", 1L)),
                r("lend", Map.of("S", 1L), Map.of("A", 1L)), r("repay", Map.of("A", 1L), Map.of("S", 1L)));
        for (long amount : new long[]{1, Long.MAX_VALUE})
            solve("integer-startup-refinement-" + amount, thresholds, "P", amount,
                    Map.of("A", 1L, "B", 1L, "S", 1L), Map.of("S", 1L), true);
        solve("coproduct-mixed", List.of(r("r1", Map.of("R", 1L), Map.of("A", 1L, "B", 1L)),
                r("r2", Map.of("S", 1L), Map.of("A", 1L)),
                r("join", Map.of("A", 2L, "B", 1L), Map.of("P", 1L))),
                "P", 1, Map.of("R", 1L, "S", 1L), Map.of(), true);
        var join = r("join", Map.of("A", 1L, "B", 1L, "C", 1L), Map.of("P", 1L));
        solve("fractional-triangle", List.of(r("ab", Map.of("R", 1L), Map.of("A", 1L, "B", 1L)),
                r("ac", Map.of("R", 1L), Map.of("A", 1L, "C", 1L)),
                r("bc", Map.of("R", 1L), Map.of("B", 1L, "C", 1L)), join),
                "P", 1, Map.of("R", 2L), Map.of(), true);
        solve("integer-triangle-impossible", List.of(
                r("ab", Map.of("RA", 1L, "RB", 1L), Map.of("A", 1L, "B", 1L)),
                r("ac", Map.of("RA", 1L, "RC", 1L), Map.of("A", 1L, "C", 1L)),
                r("bc", Map.of("RB", 1L, "RC", 1L), Map.of("B", 1L, "C", 1L)), join),
                "P", 1, Map.of("RA", 1L, "RB", 1L, "RC", 1L), Map.of(), false);
    }
}
