// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CountPeriodPipelineTest.*;

/** The fixed path gets the reference counts. The planner gets only the order. */
public final class NextPeriodTest {
    public static void main(String[] args) throws Exception {
        String name = args.length == 0 ? "ratio-tight-16" : args[0];
        Fixture f = read(name);
        proposal(f, true);
        proposal(f, false);
        var b = budget();
        try (var model = RecipeCountModel.forShell(f.recipes(), Map.of("target", BigInteger.ONE),
                f.stock(), Set.of(), b)) {
            var counts = model.recipes.stream().map(r -> f.counts().get(r.id())).toArray(BigInteger[]::new);
            try (var trial = new CountSchedule<>(model, counts, b)) {
                while (!trial.step()) {}
                check(trial.result() == CountSchedule.Result.WITNESS, String.valueOf(trial.result()));
                verify(f, trial.witness(), f.stock(), f.counts(), true);
            }
        }
        check(b.reservedBytes() == 0, "Fixed schedule leaked");
        b = budget();
        var plan = new GraphPlanner<>(new GraphCompiler<>(f.recipes())).plan("target", 1, f.stock(), false, true, b);
        check(plan != null && plan.status().executable() && plan.missingExact().isEmpty(), "FULL did not produce a plan");
        PlanVerifier.verify(plan);
        var initial = new LinkedHashMap<String, Long>();
        plan.initialExact().forEach((key, count) -> {
            check(count.compareTo(BigInteger.valueOf(f.stock().getOrDefault(key, 0L))) <= 0, "Invented stock");
            initial.put(key, count.longValueExact());
        });
        verify(f, plan.steps(), initial, plan.patternTimesExact(), false);
        check(b.reservedBytes() == 0, "Planner leaked");

        var a = recipe("a", Map.of("B", 1L), Map.of("A", 2L));
        var c = recipe("b", Map.of("A", 1L), Map.of("B", 1L));
        reject(a, c, Set.of());
        reject(a, new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("A", 1L, 0, true)),
                Map.of("B", 1L)), Set.of());
        reject(a, recipe("b", Map.of("C", 1L), Map.of("A", 1L)), Set.of());
        reject(a, c, Set.of("A"));
        reject(a, recipe("b", Map.of("A", 1L), Map.of("B", 1L, "C", 1L)), Set.of());
        for (boolean coproduct : List.of(false, true)) {
            for (boolean reverse : List.of(false, true)) {
                prefix(coproduct, reverse, 1, 33);
                prefix(coproduct, reverse, 0, 33);
                prefix(coproduct, reverse, 1, 32);
            }
        }
        prefix(false, false, 1, 0);
    }

    // Check the reverse construction directly. A different strategy may
    // legitimately finish first in either of the two full searches.
    private static void proposal(Fixture f, boolean fixed) {
        int n = f.recipes().size() - 1;
        var cycle = f.recipes().subList(0, n);
        var finish = f.recipes().get(n);
        var demand = new LinkedHashMap<String, BigInteger>();
        finish.inputs().forEach((k, v) -> demand.put(k, BigInteger.valueOf(v)));
        var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
        cycle.forEach(r -> bindings.put(r.id(), r));
        var b = budget();
        try (var model = fixed ? CountScheduleInput.fixed(cycle, demand, f.stock(), Set.of(), b) : null;
             var trial = fixed ? UniqueRegionPeriod.fixed(model, java.util.stream.IntStream.range(0, n).toArray(),
                     cycle.stream().map(r -> f.counts().get(r.id())).toArray(BigInteger[]::new), null, b)
                     : new UniqueRegionPeriod<>(cycle, bindings, demand, f.stock(), Set.of(), "target",
                             1, false, true, b).cyclicComponent()) {
            while (!trial.step()) {}
            var choice = trial.result();
            check(choice != null, "No repeat available for the delivery");
            var word = new PlanStep.Sequence(List.of(PlanStep.repeat(choice.body(), choice.runs()),
                    new PlanStep.Batch(finish.id(), 1)));
            verify(f, word, f.stock(), fixed ? f.counts() : PlanCountComputation.of(word), true);
        }
        check(b.reservedBytes() == 0, "Region proposal leaked");
    }

    // Preparation spends one fuel. Only the remaining fuel can run the cycle.
    // A coproduct directs the same problem through the period beam.
    private static void prefix(boolean coproduct, boolean reverse, long ore, long fuel) {
        var recipes = new ArrayList<>(List.of(
                recipe("p", Map.of("A", 32L), Map.of("P", 1L)),
                recipe("grow", Map.of("B", 1L, "fuel", 1L),
                        coproduct ? Map.of("A", 2L, "slag", 1L) : Map.of("A", 2L)),
                recipe("return", Map.of("A", 1L), Map.of("B", 1L)),
                recipe("start", Map.of("X", 1L), Map.of("B", 1L)),
                recipe("prep", Map.of("ore", 1L, "fuel", 1L), Map.of("X", 1L))));
        if (reverse) Collections.reverse(recipes);
        var stock = Map.of("ore", ore, "fuel", fuel);
        var n = BigInteger.valueOf(32);
        var counts = Map.of("prep", BigInteger.ONE, "start", BigInteger.ONE, "grow", n, "return", n, "p", BigInteger.ONE);
        var b = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forShell(recipes, Map.of("P", BigInteger.ONE), stock, Set.of(), b);
             var trial = new CountPeriodSchedule<>(model, recipes.stream().map(r -> counts.get(r.id()))
                     .toArray(BigInteger[]::new), b)) {
            while (!trial.step()) {}
            if (ore >= 1 && fuel >= 33) {
                check(trial.witness() != null && trial.fold() != null, "missing prefix witness");
                CountPeriodBoundaryTest.replay(trial.witness(), recipes, stock, counts);
            } else check(trial.witness() == null && trial.fold() == null, "accepted an unfunded prefix or repeat");
        }
        check(b.reservedBytes() == 0, "prefix workspace leak");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, WORK, 256L << 20, () -> false, System::nanoTime);
    }

    private static void reject(GraphRecipe<String> a, GraphRecipe<String> b, Set<String> external) {
        var budget = budget();
        try (var trial = new UniqueRegionPeriod<>(List.of(a, b), Map.of("a", a, "b", b),
                Map.of("A", BigInteger.ONE), Map.of(), external, "A", 1, false, true, budget)) {
            while (!trial.step()) {}
            check(trial.result() == null, "Unexpected proposal");
        }
        check(budget.searchWork() > 0, "Rejection was not checked");
        check(budget.reservedBytes() == 0, "Rejected candidate leaked memory");
    }
}
