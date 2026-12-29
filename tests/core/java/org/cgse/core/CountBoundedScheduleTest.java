// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Fixed multiset scheduling compared to all legal single-recipe firings. */
public final class CountBoundedScheduleTest {
    private static boolean possible(List<GraphRecipe<Integer>> actions, int[] counts, long[] held, Set<Integer> external) {
        boolean complete = true;
        next: for (int i = 0; i < counts.length; i++) {
            if (counts[i] == 0) continue;
            complete = false;
            var action = actions.get(i);
            for (var e : action.inputs().entrySet())
                if (!external.contains(e.getKey()) && e.getValue() > held[e.getKey()]) continue next;
            var after = held.clone();
            action.inputs().forEach((k, v) -> after[k] -= v);
            action.outputs().forEach((k, v) -> after[k] += v);
            counts[i]--;
            boolean found = possible(actions, counts, after, external);
            counts[i]++;
            if (found) return true;
        }
        return complete;
    }

    private static long solve(List<GraphRecipe<Integer>> actions, int[] counts, long[] stock, Set<Integer> external,
                              long work, boolean expected) {
        var b = new PlanningBudget(0, work, () -> false);
        var amounts = Arrays.stream(counts).mapToObj(BigInteger::valueOf).toArray(BigInteger[]::new);
        var held = new LinkedHashMap<Integer, Long>();
        for (int i = 0; i < stock.length; i++) held.put(i, stock[i]);
        try (var input = CountScheduleInput.fixed(actions, Map.of(), held, external, b);
             var schedule = new CountBoundedSchedule<>(input, amounts, b)) {
            while (!schedule.step()) {}
            if (schedule.result() != (expected ? CountSchedule.Result.WITNESS : CountSchedule.Result.DEAD))
                throw new AssertionError("Oracle expected feasible=" + expected + " but got " + schedule.result());
            if (expected) {
                var names = new HashMap<String, GraphRecipe<Integer>>();
                actions.forEach(a -> names.put(a.id(), a));
                var summary = SequenceSummary.of(schedule.witness(), names);
                for (var e : summary.required().entrySet()) {
                    int key = e.getKey();
                    if (!external.contains(key) && e.getValue().compareTo(valueOf(stock[key])) > 0)
                        throw new AssertionError("Unfunded output prefix");
                }
            }
            return b.searchWork();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Bounded solver leaked memory");
        }
    }

    public static void main(String[] args) {
        var random = new Random(53489027);
        int feasible = 0;
        for (int trial = 0; trial < 320; trial++) {
            int n = 2 + random.nextInt(3), keys = 3 + random.nextInt(2);
            var actions = new ArrayList<GraphRecipe<Integer>>();
            for (int i = 0; i < n; i++) {
                var in = new ArrayList<GraphRecipe.Slot<Integer>>();
                var out = new LinkedHashMap<Integer, Long>();
                for (int key = 0; key < keys; key++) {
                    int a = random.nextInt(3), b = random.nextInt(3);
                    if (a > 0) in.add(new GraphRecipe.Slot<>(key, a));
                    if (b > 0) out.put(key, (long) b);
                }
                if (out.isEmpty()) out.put(0, 1L);
                actions.add(new GraphRecipe<>("r" + i, "r" + i, in, out));
            }
            int[] counts = random.ints(n, 1, 3).toArray();
            long[] stock = random.longs(keys, 0, 4).toArray();
            Set<Integer> external = trial % 3 == 0 ? Set.of(0) : Set.of();
            boolean expected = possible(actions, counts, stock, external);
            if (expected) feasible++;
            solve(actions, counts, stock, external, 1_000_000, expected);
        }
        if (feasible == 0 || feasible == 320) throw new AssertionError("Oracle did not exercise both outcomes");
        var catalyst = new GraphRecipe<>("loop", "loop",
                List.of(new GraphRecipe.Slot<>(0, 3)), Map.of(0, 2L, 1, 1L));
        for (boolean enough : new boolean[]{false, true}) {
            var counts = new int[]{37};
            var stock = new long[]{enough ? 39 : 38, 0};
            long used = solve(List.of(catalyst), counts, stock, Set.of(), 1_000_000, enough);
            solve(List.of(catalyst), counts, stock, Set.of(), used, enough);
            try {
                solve(List.of(catalyst), counts, stock, Set.of(), used - 1, enough);
                throw new AssertionError("Missing final debit");
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
        }
        System.out.println("320 multiset oracles, feasible=" + feasible + ", exact and short 37-firing boundaries");
    }
}
