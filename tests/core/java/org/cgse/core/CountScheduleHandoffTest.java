// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CountPeriodPipelineTest.recipe;

/** A refused POR label must leave room for a complete fixed-count proof. */
public final class CountScheduleHandoffTest {
    private static List<GraphRecipe<String>> rules() {
        var rules = new ArrayList<GraphRecipe<String>>();
        // Many legal prefixes, independent of the split and refund below.
        for (int i = 0; i < 12; i++)
            rules.add(recipe("move" + i, Map.of("x", 1L), Map.of("y", 1L)));
        // a+b+z+w stays one. The refund requires two. Either direction
        // passes optimistic activation because bank/draw can lend a token.
        rules.add(recipe("left", Map.of("a", 1L), Map.of("z", 1L)));
        rules.add(recipe("right", Map.of("a", 1L), Map.of("w", 1L)));
        rules.add(recipe("refund", new TreeMap<>(Map.of("w", 1L, "z", 1L)), Map.of("a", 2L)));
        rules.add(recipe("bank", Map.of("a", 1L), Map.of("b", 1L)));
        rules.add(recipe("draw", Map.of("b", 1L), Map.of("a", 1L)));
        rules.add(recipe("supply", Map.of(), Map.of("a", 1L)));
        return rules;
    }

    private static void check(long memory, CountSchedule.Result expected) {
        var rules = rules();
        var counts = new BigInteger[rules.size()];
        Arrays.fill(counts, BigInteger.ONE);
        counts[counts.length - 1] = BigInteger.ZERO;
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, memory, () -> false, System::nanoTime);
        try (var model = CountScheduleInput.fixed(rules, Map.of(), Map.of("x", 12L, "a", 1L), Set.of(), budget);
             var schedule = new CountSchedule<>(model, counts, budget)) {
            CountFrontierChecks.finish(budget, 128, schedule::step);
            if (schedule.result() != expected || schedule.witness() != null)
                throw new AssertionError(schedule.result() + " at " + memory + " bytes, " + budget.diagnostics());
            var conflicts = new ArrayList<CountConflict>();
            long bytes = schedule.publishConflict(conflicts);
            try {
                if (expected == CountSchedule.Result.UNKNOWN) {
                    if (bytes != 0 || !conflicts.isEmpty()) throw new AssertionError("Memory cutoff learned a conflict");
                } else {
                    var supplied = counts.clone();
                    supplied[supplied.length - 1] = BigInteger.ONE;
                    if (conflicts.size() != 1 || !conflicts.get(0).impliedBy(counts, counts, budget)
                            || conflicts.get(0).impliedBy(supplied, supplied, budget))
                        throw new AssertionError("Failed multiset excluded the available supplier");
                }
            } finally { budget.release(bytes); }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Fixed schedule leaked");
    }

    private static void reverseStart(boolean supplied, long stock) {
        var rules = new ArrayList<>(rules().subList(0, 14));
        var initial = Map.of("x", 12L, "a", stock);
        var counts = new BigInteger[rules.size()];
        Arrays.fill(counts, BigInteger.ONE);
        var budget = new PlanningBudget(0, 2_000_000, 200_000L, () -> false, System::nanoTime);
        var external = supplied ? Set.of("a") : Set.<String>of();
        try (var model = CountScheduleInput.fixed(rules, Map.of(), initial, external, budget);
             var schedule = new CountSchedule<>(model, counts, budget)) {
            while (!schedule.step()) {}
            if (stock < 2 && !supplied) {
                // Each debit alone is affordable. Neither returns a token.
                if (schedule.result() != CountSchedule.Result.DEAD || schedule.witness() != null)
                    throw new AssertionError("Negative reverse inventory accepted two debits");
            } else {
                var expected = new LinkedHashMap<String, BigInteger>();
                for (var rule : rules) expected.put(rule.id(), BigInteger.ONE);
                if (schedule.witness() == null) throw new AssertionError("Lost a funded second debit");
                CountChainScheduleTest.verify(schedule.witness(), rules, Map.of("x", 12L, "a", 2L), expected);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Reverse start leaked");
    }

    public static void main(String[] args) {
        check(400_000, CountSchedule.Result.UNKNOWN);
        check(3_000_000, CountSchedule.Result.DEAD);
        reverseStart(false, 1L);
        reverseStart(false, 2L);
        reverseStart(true, 1L);
        System.out.println("Fixed multiset memory handoff and proof scope");
    }
}
