// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;
import java.util.Set;

public final class CountScheduleBulkStartTest {

    private static GraphRecipe<String> rule(String id, String in, long debit, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, debit)), Map.of(out, 1L));
    }

    private static long calls(PlanStep word) {
        if (word instanceof PlanStep.Batch) return 1;
        if (word instanceof PlanStep.Repeat repeat)
            return Math.multiplyExact(repeat.times(), calls(repeat.body()));
        long total = 0;
        for (PlanStep child : ((PlanStep.Sequence) word).children()) total = Math.addExact(total, calls(child));
        return total;
    }

    private static void run(GraphMode mode, boolean reverse) {
        long n = 1_000_003;
        GraphRecipe<String> a = rule("A", "raw", 1, "x"), b = rule("B", "x", 7, "y"),
                c = rule("C", "y", 2, "p");
        var recipes = reverse ? List.of(c, b, a) : List.of(a, b, c);
        var stock = Map.of("raw", 14 * n);
        var counts = Map.of("A", BigInteger.valueOf(14 * n), "B", BigInteger.valueOf(2 * n), "C", BigInteger.valueOf(n));
        var runs = recipes.stream().map(r -> counts.get(r.id())).toArray(BigInteger[]::new);
        var budget = new PlanningBudget(0, 100_000, () -> false);
        try (var model = CountScheduleInput.fixed(recipes, Map.of("p", BigInteger.valueOf(n)), stock, Set.of(), budget)) {
            model.graphMode = mode;
            try (var schedule = new CountSchedule<>(model, runs, budget).retainWitnessForAssembly()) {
                for (int attempt = 0; attempt < 2; attempt++) {
                    while (!schedule.step()) {}
                    if (schedule.result() != CountSchedule.Result.WITNESS) throw new AssertionError("lost order");
                    var plan = new GraphPlan<>("p", n, false, schedule.witness(), Map.of("A", a, "B", b, "C", c),
                            stock, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                    PlanVerifier.verify(plan);
                    if (!plan.patternTimesExact().equals(counts)) throw new AssertionError("lost demand");
                    if (attempt == 0) {
                        if (calls(plan.steps()) != 3) throw new AssertionError("divisible DAG split into unit sends");
                        if (!schedule.retryAfterRejectedWitness()) throw new AssertionError("no continuation");
                    }
                }
                if (mode == GraphMode.ACYCLIC && budget.diagnostics().toString().contains("count_recurrence"))
                    throw new AssertionError("restricted graph entered cycle recovery");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked schedule");
    }

    public static void main(String[] args) {
        for (GraphMode mode : GraphMode.values()) for (boolean reverse : new boolean[]{false, true}) run(mode, reverse);
        System.out.println("CountScheduleBulkStartTest OK");
    }
}
