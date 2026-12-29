// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Competing consumers draw on outputs made in a loop, a previous component or a tight return path. */
public final class CountScheduleRoundTest {
    private static GraphRecipe.Slot<String> port(String key, long units) {
        return new GraphRecipe.Slot<>(key, units);
    }

    @SafeVarargs
    private static GraphRecipe<String> action(String id, Map<String, Long> out, GraphRecipe.Slot<String>... in) {
        return new GraphRecipe<>(id, id, List.of(in), out);
    }

    private static void recover(List<GraphRecipe<String>> actions, Map<String, Long> stock,
                                Map<String, Long> counts, long target, int... components) {
        recoverUnder(100_000, actions, stock, counts, target, components);
    }

    private static void recoverUnder(long limit, List<GraphRecipe<String>> actions, Map<String, Long> stock,
                                     Map<String, Long> counts, long target, int... components) {
        var budget = new PlanningBudget(0, limit, () -> false);
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        actions.forEach(r -> recipes.put(r.id(), r));
        var runs = actions.stream().map(r -> BigInteger.valueOf(counts.get(r.id()))).toArray(BigInteger[]::new);
        if (components.length == 0) components = new int[runs.length];
        PlanStep word;
        try (var model = CountScheduleInput.fixed(actions, Map.of("T", BigInteger.valueOf(target)), stock, Set.of(), budget);
             var schedule = CountSchedule.componentBalanced(model, runs, components, budget)) {
            while (!schedule.step()) {}
            word = schedule.witness();
            if (word == null) throw new AssertionError("Lost balanced round " + counts);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Schedule leaked a reservation");
        var need = PlanVerifier.initial(word, recipes, "T", target, Map.of());
        need.forEach((key, q) -> {
            if (q > stock.getOrDefault(key, 0L)) throw new AssertionError("Unpaid prefix " + key);
        });
        var plan = new GraphPlan<>("T", target, false, word, recipes, need, Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        if (!plan.patternTimes().equals(counts)) throw new AssertionError("Lost physical execution counts");
    }

    private static void funded(long n, int a, int b, int spare, int tail) {
        // Convert the one X. Pay exactly a+b from the first receipt, then the
        // same word repeats with a conversions of X. Finish with a-1 conversions.
        var actions = List.of(action("make", Map.of("T", (long) a + b + spare), port("L", a), port("R", b)),
                action("left", Map.of("L", 1L), port("X", 1)),
                action("right", Map.of("R", 1L), port("Y", 1)),
                action("first", Map.of("X", 1L), port("T", 1)),
                action("second", Map.of("Y", 1L), port("T", 1)));
        // On the next scan, raw registration order may spend the first
        // receipt before the starter gets another chance to produce.
        var order = new ArrayList<>(actions);
        for (int i = 0; i < (tail == 0 ? order.size() : 1); i++) {
            recover(order, Map.of("X", 1L, "L", a - 1L, "R", (long) b),
                    Map.of("make", n, "left", n * a, "right", n * b, "first", n * a + tail, "second", n * b),
                    n * spare - tail);
            Collections.rotate(order, 1);
        }
    }

    private static void scarce(long n) {
        // A cycle is x,y,join,x,finish. Paying both x up front strands y.
        var actions = List.of(action("start", Map.of("A", 2L), port("ore", 1)),
                action("x", Map.of("X", 1L), port("A", 1)),
                action("y", Map.of("Y", 1L), port("A", 1)),
                action("join", Map.of("Z", 1L, "A", 2L), port("X", 1), port("Y", 1)),
                action("finish", Map.of("T", 1L, "A", 1L), port("X", 1), port("Z", 1)));
        recover(actions, Map.of("ore", 1L), Map.of("start", 1L, "x", 2 * n, "y", n, "join", n, "finish", n),
                n, 0, 1, 1, 1, 1);
    }

    private static void tight(long n) {
        // One legal cycle is split, sell, sell, turn, sell, join, sell, turn.
        // All eight M are needed. Taking both turns at once can strand the join.
        var actions = List.of(action("join", Map.of("B", 1L), port("A", 4), port("M", 2)),
                action("sell", Map.of("A", 1L, "T", 1L), port("D", 1), port("M", 1)),
                action("split", Map.of("C", 2L, "M", 8L), port("B", 1)),
                action("turn", Map.of("D", 2L), port("C", 1), port("M", 1)));
        recover(actions, Map.of("A", 1L, "B", 1L, "D", 2L),
                Map.of("join", n, "sell", 4 * n, "split", n, "turn", 2 * n), 4 * n);
    }

    // The common transfer has to fire again between adjacent distinct
    // selectors. No scan or compressed repeated word covers both selectors.
    private static void serialSelectors(int stages) {
        var actions = new ArrayList<GraphRecipe<String>>();
        var counts = new LinkedHashMap<String, Long>();
        actions.add(action("transfer", Map.of("A", 1L), port("B", 1)));
        counts.put("transfer", (long) stages);
        for (int i = 0; i < stages; i++) {
            String id = "select" + i;
            String next = i + 1 == stages ? "T" : "key" + (i + 1);
            actions.add(action(id, Map.of("B", 1L, next, 1L), port("A", 1), port("key" + i, 1)));
            counts.put(id, 1L);
        }
        recoverUnder(4_000_000, actions, Map.of("key0", 1L, "B", 1L), counts, 1);
    }

    public static void main(String[] args) {
        serialSelectors(513);
        scarce(1_003);
        tight(79);
        funded(1_000_003, 6, 4, 4, 0);
        funded((1L << 41) + 1, 4, 7, 13, 0);
        // After the first branch has paid eight, rounding the remaining
        // amount up by the divisor alone underestimates the per-round need.
        funded(3, 8, 2, 1, 0);
        funded(23, 4, 7, 13, 1);
    }
}
