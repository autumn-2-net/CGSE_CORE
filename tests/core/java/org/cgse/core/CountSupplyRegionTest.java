// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** An infeasible firing vector can require activating an entirely absent chain. */
public final class CountSupplyRegionTest {
    public static void main(String[] args) {
        for (int length : new int[]{1, 4, 27}) {
            for (int permutation = 0; permutation < 6; permutation++) test(length, permutation);
        }
        // Isolate the closure over dormant sources from order recovery.
        // The known path runs in topological order when activated.
        test(1427, -1);
        System.out.println("CountSupplyRegionTest PASS");
    }

    private static GraphRecipe<String> rule(String id, String input, String output, long amount) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1L)), Map.of(output, amount));
    }

    private static void test(int length, int permutation) {
        var rules = new ArrayList<GraphRecipe<String>>();
        var expected = new HashSet<String>();
        var solution = new HashSet<String>();
        String key = "feed";
        for (int i = 1; i <= length; i++) {
            var id = "source" + i;
            String next = "water" + i;
            rules.add(rule(id, key, next, 1));
            expected.add(id);
            solution.add(id);
            key = next;
        }
        rules.add(rule("finish", key, "goal", 1));
        rules.add(rule("multiply", key, key, 2));
        rules.add(rule("read", key, key, 1));
        rules.add(rule("other", "raw", "unrelated", 1));
        rules.add(rule("behindBoundary", "raw", "feed", 1));
        expected.add("multiply");
        expected.add("finish");
        solution.add("finish");
        if (permutation >= 0) Collections.shuffle(rules, new Random(permutation));

        var budget = new PlanningBudget(0, 500_000, 500_000, 0, 16L << 20, () -> false, System::nanoTime, true);
        try (var model = CountScheduleInput.fixed(rules, Map.of("goal", ONE), Map.of(), Set.of("feed"), budget)) {
            var original = new BigInteger[rules.size()];
            var repaired = new BigInteger[rules.size()];
            for (int i = 0; i < rules.size(); i++) {
                String id = rules.get(i).id();
                original[i] = id.equals("finish") ? ONE : ZERO;
                repaired[i] = solution.contains(id) ? ONE : ZERO;
            }
            try (var schedule = new CountSchedule<>(model, original, budget)) {
                while (!schedule.step()) {}
                if (schedule.witness() != null) throw new AssertionError("Borrowed missing startup");
                var found = new HashSet<String>();
                long before = budget.reservedBytes();
                schedule.failureRegion().stream().forEach(i -> found.add(rules.get(i).id()));
                if (!found.equals(expected)) throw new AssertionError(found + " != " + expected);
                if (budget.reservedBytes() != before) throw new AssertionError("Repair index leaked");
            }
            try (var schedule = new CountSchedule<>(model, repaired, budget)) {
                while (!schedule.step()) {}
                if (schedule.witness() == null) throw new AssertionError("Lost activation chain");
                var physical = new LinkedHashMap<String, GraphRecipe<String>>();
                for (var recipe : rules) physical.put(recipe.id(), recipe);
                var need = PlanVerifier.initialExact(schedule.witness(), physical, "goal", 1L, Map.of());
                if (!need.equals(Map.of("feed", ONE))) throw new AssertionError("Wrong debit " + need);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Schedule memory retained");
    }
}
