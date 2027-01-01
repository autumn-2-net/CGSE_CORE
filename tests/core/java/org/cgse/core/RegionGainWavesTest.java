// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A simple 9:1 gain cycle. Group only funded laps, including the short tail. */
public final class RegionGainWavesTest {
    private static GraphRecipe<String> recipe(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }

    private static void check(boolean pass, String message) {
        if (!pass) throw new AssertionError(message);
    }

    public static void main(String[] args) {
        int cases = 0;
        for (int cap : new int[]{1, 2, 3, 65})
            for (long stock : new long[]{1, 2, 5, 100})
                for (long units : new long[]{1, 10, 17, 41, 52, 73}) {
                    run(cap, stock, units, cases++);
                }
        System.out.println("Checked " + cases + " funded-wave schedules");
    }

    private static void run(int cap, long stock, long units, int order) {
        var recipes = new ArrayList<>(List.of(
                recipe("solid", Map.of("liquid", 1L, "feed", 1L), Map.of("crystal", 1L)),
                recipe("separate", Map.of("gas", 100L), Map.of("liquid", 1L)),
                recipe("vaporize", Map.of("crystal", 1L, "carrier", 100L), Map.of("gas", 900L)),
                recipe("fresh", Map.of("ore", 1L), Map.of("carrier", 1L))));
        Collections.shuffle(recipes, new Random(order));
        long laps = (units + 7) / 8;
        var expected = Map.of("fresh", 100 * laps, "vaporize", laps, "separate", units + laps, "solid", units + laps);
        // No rounding of the last wave can hide under surplus feed.
        var initial = Map.of("crystal", stock, "gas", order % 100L, "ore", 100 * laps, "feed", units + laps);
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(recipes);
        try (var source = compiler.begin("crystal", Set.of(), Map.of(), Set.of(), budget)) {
            while (!source.step()) {}
            try (var solve = new GraphSolve<>(source.result(), "crystal", units, initial, Set.of(), Map.of(),
                    true, true, budget, 0, new CatalystPolicy(cap, 0), initial)) {
                while (!solve.step()) {}
                var plan = solve.result();
                var description = cap + "/" + stock + "/" + units + " " + plan.steps();
                check(plan.status().executable() && plan.patternTimes().equals(expected), description);
                long width = Math.min(laps, Math.min(cap, stock));
                check(plan.seeds().equals(Map.of("crystal", width)), description);
                check(plan.initial().getOrDefault("crystal", 0L) == width, description);
                plan.initial().forEach((key, n) -> check(n <= initial.getOrDefault(key, 0L), description));
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
        }
        check(budget.reservedBytes() == 0, "Leaked wave account");
    }
}
