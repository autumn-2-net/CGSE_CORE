// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;


/** Terminal debits cannot be part of the finite conversion cycle. */
public final class SeedTerminalConversionTest {
    private static final GraphRecipe<Integer> DELIVER = recipe("out", 1, Map.of(0, 1L));

    private static GraphRecipe<Integer> recipe(String id, int from, Map<Integer, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1, 0)), outputs);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 262144, 32L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }

    private static List<GraphRecipe<Integer>> catalog(String kind) {
        var inputs = new ArrayList<GraphRecipe.Slot<Integer>>();
        inputs.add(new GraphRecipe.Slot<>(2, 1, 0, kind.equals("configuration")));
        for (int j = 0; j < 127; j++) inputs.add(new GraphRecipe.Slot<>(3 + j, 1, j + 1));
        var back = new GraphRecipe<>("ba", "ba", inputs, Map.of(1, kind.equals("growth") ? 2L : 1L));
        var rules = new ArrayList<>(List.of(DELIVER, recipe("ab", 1, Map.of(2, 1L)), back));
        if (kind.equals("return")) rules.add(recipe("bonus", 2, Map.of(2, 1L, 130, 1L)));
        if (kind.equals("alternative")) {
            rules.add(recipe("grow", 1, Map.of(3, 2L)));
            rules.add(recipe("recover", 3, Map.of(1, 1L)));
        }
        return rules;
    }

    public static void main(String[] args) {
        for (String kind : List.of("passive", "growth", "return", "configuration", "alternative")) {
            var b = budget();
            try (var guard = new SeedStartupGuard<>(catalog(kind), SequenceSummary.recipe(DELIVER),
                    Map.of(1, 1L), Map.of(), Set.of(), 0, 1, b)) {
                while (!guard.step()) {}
                check(guard.lost().isEmpty() == kind.equals("passive"), "Startup changed for " + kind);
            }
            check(b.reservedBytes() == 0, "Guard leak");
        }
        // A+B is conserved in the passive loop and delivery spends one A.
        // A user-specified final A therefore requires a second starting token.
        var compiler = new GraphCompiler<>(catalog("passive"));
        for (long initial : new long[]{1, 2}) for (boolean explicit : new boolean[]{true, false}) {
            var b = budget();
            var reserve = explicit ? Map.of(1, 1L) : Map.<Integer, Long>of();
            var request = new GraphPlanningWork<>(compiler, 0, 1, Map.of(1, initial), Set.of(), reserve, true, false, b);
            var result = PlanRetention.solve(request, b);
            check(result.status().executable() == (!explicit || initial == 2), "Explicit inventory bypass");
            if (result.status().executable()) {
                check(result.seeds().equals(reserve), "Wrong final reserve");
                check(result.patternTimesExact().equals(Map.of("out", BigInteger.ONE)), "Unexpected primary");
            }
            check(b.reservedBytes() == 0, "Planner leak");
        }
        System.out.println("SeedTerminalConversionTest PASS");
    }
}
