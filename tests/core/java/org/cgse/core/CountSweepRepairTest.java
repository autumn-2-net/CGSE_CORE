// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.valueOf;

/** Reverse a stuck multiset, retry the same counts and keep long loops compressed. */
public final class CountSweepRepairTest {
    public static void main(String[] args) {
        var join = new GraphRecipe<>("join", "join",
                List.of(new GraphRecipe.Slot<>("l", 1), new GraphRecipe.Slot<>("r", 1)), Map.of("a", 2L));
        // Taking "end" first drains the only seven startup units. One legal order
        // is (left, right, join)^10, extra, right, join, end.
        run(List.of(edge("end", "a", 7, "z"), edge("left", "a", 1, "l"),
                        edge("right", "a", 1, "r"), join, edge("extra", "a", 1, "l")),
                new BigInteger[]{ONE, valueOf(10), valueOf(11), valueOf(11), ONE}, 7, true);
        run(List.of(edge("end", "a", 1, "z"), edge("out", "a", 1, "b"), edge("back", "b", 1, "a")),
                new BigInteger[]{ONE, valueOf(100), valueOf(100)}, 1, false);
        System.out.println("CountSweepRepairTest passed");
    }

    private static GraphRecipe<String> edge(String id, String source, long need, String output) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(source, need)), Map.of(output, 1L));
    }

    private static void run(List<GraphRecipe<String>> recipes, BigInteger[] counts, long seed, boolean retry) {
        var budget = new PlanningBudget(0, 200_000, 200_000, 8192, 16L << 20, () -> false, System::nanoTime, true);
        try (var model = RecipeCountModel.forShell(recipes, Map.of("z", ONE), Map.of("a", seed), Set.of(), budget);
             var schedule = new CountSchedule<>(model, counts, budget).retainWitnessForAssembly()) {
            while (!schedule.step()) {}
            int nodes = check(schedule.witness(), recipes, counts, seed);
            if (retry) {
                if (!budget.diagnostics().contains("reverse_sweep_witness") || !schedule.retryAfterRejectedWitness())
                    throw new AssertionError("no retry after reverse witness");
                while (!schedule.step()) {}
                check(schedule.witness(), recipes, counts, seed);
            } else if (nodes >= 100) throw new AssertionError("unrolled a repeated circuit");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("schedule leaked its reservation");
    }

    private static int check(PlanStep program, List<GraphRecipe<String>> recipes, BigInteger[] counts, long seed) {
        var held = new HashMap<>(Map.of("a", seed));
        var left = new HashMap<String, Long>();
        for (int i = 0; i < counts.length; i++) left.put(recipes.get(i).id(), counts[i].longValueExact());
        int nodes = replay(program, recipes, held, left);
        held.values().removeIf(n -> n == 0);
        if (!held.equals(Map.of("z", 1L)) || left.values().stream().anyMatch(n -> n != 0))
            throw new AssertionError("wrong final inventory or counts");
        return nodes;
    }

    private static int replay(PlanStep step, List<GraphRecipe<String>> recipes, Map<String, Long> held, Map<String, Long> left) {
        if (step instanceof PlanStep.Batch b) {
            var r = recipes.stream().filter(x -> x.id().equals(b.recipe())).findFirst().orElseThrow();
            if (left.merge(r.id(), -b.runs(), Long::sum) < 0) throw new AssertionError("extra batch");
            for (long i = 0; i < b.runs(); i++) {
                r.inputs().forEach((key, amount) -> {
                    if (held.merge(key, -amount, Long::sum) < 0) throw new AssertionError("unfunded " + key);
                });
                r.outputs().forEach((key, amount) -> held.merge(key, amount, Long::sum));
            }
            return 1;
        }
        int nodes = 0;
        if (step instanceof PlanStep.Sequence s) {
            for (PlanStep child : s.children()) nodes += replay(child, recipes, held, left);
        } else if (step instanceof PlanStep.Repeat r) {
            for (long i = 0; i < r.times(); i++) nodes = replay(r.body(), recipes, held, left);
        } else throw new AssertionError("no witness");
        return nodes + 1;
    }
}
