// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static org.cgse.core.MissingMaterialExpansionTest.*;

/** Distinct demands must survive. Recurring inventory retires only the stalled ordering. */
public final class DemandProgressTest {
    private static void solve(List<GraphRecipe<String>> rows, Map<String, BigInteger> goals,
                              Map<String, BigInteger> held, boolean expected) {
        var b = budget(500_000);
        var rules = index(rows);
        var search = new DemandExpansion<>(rules, held, goals, b);
        try {
            while (!search.step()) {}
            var word = search.result();
            check((word != null) == expected, "demand outcome");
            if (word != null) {
                var inventory = new HashMap<>(held);
                fire(word, rules, inventory);
                for (var goal : goals.entrySet())
                    check(inventory.getOrDefault(goal.getKey(), BigInteger.ZERO).compareTo(goal.getValue()) >= 0, goal);
            }
            System.out.println("rules=" + rows.size() + " goals=" + goals.size() + " witness=" + expected + " work=" + b.nodes());
        } finally {
            search.close();
            check(b.reservedBytes() == 0, "retained demand workspace");
        }
    }

    private static GraphRecipe<String> edge(String from, String to) {
        return recipe(from, Map.of(from, 1L), Map.of(to, 1L));
    }

    private static List<GraphRecipe<String>> carriers() {
        return List.of(
                recipe("left", Map.of("L", 1L), Map.of("R", 1L, "bridge", 1L)),
                recipe("right", Map.of("R", 1L), Map.of("L", 1L, "bridge", 1L)),
                edge("bridge", "part"));
    }

    // Every inner demand switches producer. The two one-shot bodies and
    // their ranked producer lists are not part of the execution history.
    private static void alternatingCarrier() {
        var rows = new ArrayList<>(carriers());
        rows.add(recipe("finish", Map.of("part", 2048L), Map.of("G", 1L)));
        var rules = index(rows);
        var stock = Map.of("L", ONE);
        var b = new PlanningBudget(0, 500_000, 2560L << 10, () -> false, System::nanoTime);
        try (var search = new DemandExpansion<>(rules, stock, Map.of("G", ONE), b)) {
            while (!search.step()) {}
            var inventory = new HashMap<>(stock);
            fire(search.result(), rules, inventory);
            inventory.values().removeIf(BigInteger.ZERO::equals);
            check(inventory.equals(Map.of("G", ONE, "L", ONE)), inventory);
        }
        check(b.reservedBytes() == 0, "alternating demand workspace");
    }

    private static void compactPreview() {
        // U and V can only be exchanged. The verified compact schedule
        // borrows one V. Rebuilding every part to try a smaller loan
        // must not exhaust the request or consume the initial carrier.
        var rows = new ArrayList<>(carriers());
        rows.add(edge("V", "U"));
        rows.add(edge("U", "V"));
        var inputs = new LinkedHashMap<String, Long>();
        inputs.put("part", 4096L);
        inputs.put("U", 1L);
        rows.add(recipe("finish", inputs, Map.of("G", 1L, "V", 1L)));
        var period = new PlanStep.Sequence(List.of(new PlanStep.Batch("left", 1),
                new PlanStep.Batch("right", 1), new PlanStep.Batch("bridge", 2)));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Repeat(period, 2048),
                new PlanStep.Batch("V", 1), new PlanStep.Batch("finish", 1)));
        var paid = new GraphPlan<>("G", 1, false, word, index(rows), Map.of("L", 1L, "V", 1L),
                Map.of(), Map.of("V", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var stock = Map.of("L", 1L);
        verify(paid, stock);
        var b = new PlanningBudget(0, 500_000, 2560L << 10, () -> false, System::nanoTime);
        try (var search = new CountPayments<>(new GraphCompiler<>(rows), paid, stock,
                Set.of(), Set.of(), true, false, b)) {
            search.originalBlocked();
            while (!search.step()) {}
            var answer = search.result();
            check(answer.missing().equals(Map.of("U", 1L)) || answer.missing().equals(Map.of("V", 1L)),
                    answer.missing());
            verify(answer, stock);
            for (var option : answer.alternatives()) verify(option, stock);
        }
        check(b.reservedBytes() == 0, "paid ordering workspace");
    }

    public static void main(String[] args) {
        alternatingCarrier();
        compactPreview();
        var simultaneous = new ArrayList<GraphRecipe<String>>();
        var goals = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < 100; i++) {
            simultaneous.add(recipe("build" + i, Map.of("ore", 1L), Map.of("part" + i, 1L)));
            goals.put("part" + i, ONE);
        }
        solve(simultaneous, goals, Map.of("ore", BigInteger.valueOf(goals.size())), true);

        var choices = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 300; i++) choices.add(edge("dead" + i, "G"));
        choices.add(edge("input", "G"));
        choices.add(edge("ore", "input"));
        solve(choices, Map.of("G", ONE), Map.of("ore", ONE), true);

        var deep = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 4500; i++) deep.add(edge("step" + i, "step" + (i + 1)));
        solve(deep, Map.of("step4500", ONE), Map.of("step0", ONE), true);

        var cycle = new ArrayList<GraphRecipe<String>>();
        cycle.add(recipe("xy", Map.of("X", 1L), Map.of("Y", 1L, "slag", 1L)));
        cycle.add(recipe("yx", Map.of("Y", 1L), Map.of("X", 1L, "slag", 1L)));
        var initial = Map.of("X", ONE);
        solve(cycle, Map.of("X", ONE, "Y", ONE), initial, false);
        cycle.add(recipe("conflict", Map.of("X", 1L, "Y", 1L), Map.of("G", 1L)));
        solve(cycle, Map.of("G", ONE), initial, false);
        cycle.add(edge("other", "G"));
        cycle.add(edge("X", "other"));
        solve(cycle, Map.of("G", ONE), initial, true);
    }
}
