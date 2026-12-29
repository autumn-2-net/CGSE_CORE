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

    public static void main(String[] args) {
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
