// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Setup paid only once, followed by a repeatable process which returns its tools. */
public final class DemandPrefixTest {
    private static final BigInteger ONE = BigInteger.ONE;
    private static final BigInteger MAX = BigInteger.valueOf(Long.MAX_VALUE);

    public static void main(String[] args) {
        for (int count : new int[]{1, 7, 64, 256}) {
            for (int scarce : new int[]{0, count / 2, count - 1}) {
                expansion(count, scarce, false);
                expansion(count, scarce, true);
            }
        }
        widePrefixes();
        System.out.println("DemandPrefixTest passed, scarce setup and consumable inputs, wide signed prefixes");
    }

    private static void expansion(int count, int scarce, boolean consumable) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var tools = new LinkedHashMap<String, Long>();
        for (int i = 0; i < count; i++) {
            String name = "tool" + i;
            tools.put(name, 1L);
            add(recipes, name, Map.of(i == scarce ? "chip" : "feed", 1L), Map.of(name, 1L));
        }
        add(recipes, "assemble", tools, Map.of("part", 1L));
        if (consumable) tools.remove("tool" + scarce);
        tools.put("delivered", 1L);
        add(recipes, "finish", Map.of("part", 1L), tools);

        var goal = MAX.multiply(BigInteger.valueOf(17));
        var budget = new PlanningBudget(0, 100_000, 8L << 20, () -> false, System::nanoTime);
        var demand = new DemandExpansion<>(recipes, Map.of("chip", ONE), Map.of("delivered", goal), budget)
                .externallySupplied(Set.of("feed"));
        try {
            while (!demand.step()) {}
            if (consumable) {
                check(demand.result() == null, "A consumed tool was treated as a reusable setup");
                return;
            }
            check(demand.result() != null, "Lost the payable suffix");
            var folded = SequenceSummary.of(demand.result(), recipes);
            check(folded.required("chip").equals(ONE), "Setup charged twice");
            check(folded.delta("delivered").compareTo(goal) >= 0, "Wrong delivery");
            for (var k : folded.keys()) {
                if (k.startsWith("tool")) check(folded.required(k).signum() == 0, "Borrowed an unbuilt tool");
            }
        } finally {
            demand.close();
            check(budget.reservedBytes() == 0, "Leaked prefix analysis");
        }
    }

    private static void widePrefixes() {
        var r = new LinkedHashMap<String, GraphRecipe<String>>();
        add(r, "spend", Map.of("x", 1L << 62), Map.of("y", 1L));
        add(r, "restore", Map.of("y", 1L), Map.of("x", Long.MAX_VALUE));
        add(r, "borrow", Map.of("x", 11L), Map.of("x", 9L));
        // Before restore the x prefix reaches Long.MIN_VALUE. The word ends
        // at -3 for x and +1 for y, with an intermediate y peak of 2.
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("spend", 2),
                new PlanStep.Batch("restore", 1), new PlanStep.Batch("borrow", 1)));
        var words = new ArrayList<PlanStep>();
        words.add(new PlanStep.Repeat(body, 0));
        words.add(new PlanStep.Repeat(new PlanStep.Repeat(body, Long.MAX_VALUE), Long.MAX_VALUE));
        var budget = new PlanningBudget(0, 5000, 1L << 20, () -> false, System::nanoTime);
        var times = MAX.multiply(MAX);
        try (var work = new SummaryComputation<>(new PlanStep.Sequence(words), r, budget)) {
            while (!work.step()) {}
            var s = work.result();
            check(s.delta("x").equals(times.multiply(BigInteger.valueOf(-3))), "Lost negative delta");
            check(s.required("x").equals(ONE.shiftLeft(63).add(times.subtract(ONE).multiply(BigInteger.valueOf(3)))),
                    "Wrong wide minimum");
            check(s.delta("y").equals(times) && s.peak("y").equals(times.add(ONE)), "Wrong wide peak");
            check(s.peak("x").signum() == 0 && s.required("y").signum() == 0, "Phantom inventory");
        }
        check(budget.reservedBytes() == 0, "Leaked fold");
    }

    private static void add(Map<String, GraphRecipe<String>> recipes, String id, Map<String, Long> in, Map<String, Long> out) {
        recipes.put(id, new GraphRecipe<>(id, id, in.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out));
    }

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }
}
