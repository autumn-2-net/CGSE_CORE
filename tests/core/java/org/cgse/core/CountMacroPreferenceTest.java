// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** An optional ordering hint must never change the complete interface or suppress ties. */
public final class CountMacroPreferenceTest {
    private record Key(int id) {
        @Override public int hashCode() { return id & 1; }
    }

    private static boolean dominates(GraphRecipe<Key> first, GraphRecipe<Key> other) {
        if (!first.isOrdinary() || !other.isOrdinary() || !first.inputs().equals(other.inputs())
                || first.outputs().equals(other.outputs())) return false;
        for (var port : first.outputs().entrySet()) {
            if (other.outputs().getOrDefault(port.getKey(), 0L) < port.getValue()) return false;
        }
        return true;
    }

    private static void check(List<GraphRecipe<Key>> rows, long units) {
        var original = List.copyOf(rows);
        var expected = new ArrayList<>(original);
        expected.removeIf(first -> original.stream().anyMatch(other -> dominates(first, other)));
        var budget = new PlanningBudget(0, 10_000_000, () -> false);
        var task = new CountMacroPreference<>(rows);
        while (true) {
            long start = budget.serviceTicks();
            boolean done = CountFrontierChecks.visit(budget, units, () -> task.step(budget));
            if (budget.serviceTicks() - start >= (units + 1) * PlanningBudget.WORK_SCALE)
                throw new AssertionError("Peer scan exceeded a visit");
            if (done) break;
        }
        var order = task.preferred(budget);
        if (!rows.equals(original) || !order.equals(expected))
            throw new AssertionError("Preference dropped or duplicated a row");
        if (order.size() == rows.size() && order != rows) throw new AssertionError("Copied an unchanged view");
    }

    public static void main(String[] args) {
        var random = new Random(30841);
        int deferred = 0;
        for (int trial = 0; trial < 256; trial++) {
            var rows = new ArrayList<GraphRecipe<Key>>();
            int count = 2 + random.nextInt(27);
            for (int i = 0; i < count; i++) {
                var outputs = new LinkedHashMap<Key, Long>();
                for (int n = 1 + random.nextInt(4); n > 0; n--)
                    outputs.put(new Key(random.nextInt(6)), 1L + random.nextInt(4));
                var inputs = new ArrayList<GraphRecipe.Slot<Key>>();
                inputs.add(new GraphRecipe.Slot<>(new Key(11), 1L));
                inputs.add(new GraphRecipe.Slot<>(new Key(21 + random.nextInt(2)), 1L,
                        -1, random.nextInt(5) == 0));
                Collections.shuffle(inputs, random);
                var row = new GraphRecipe<>("r" + i, "p" + i, inputs, outputs);
                if (rows.stream().anyMatch(other -> dominates(row, other))) deferred++;
                rows.add(row);
            }
            check(rows, 1);
            Collections.shuffle(rows, random);
            check(rows, 137);
        }
        if (deferred == 0) throw new AssertionError("No positive comparisons");
        var huge = new LinkedHashMap<Key, Long>();
        for (int i = 0; i < 2048; i++) huge.put(new Key(i), Long.MAX_VALUE);
        var rows = new ArrayList<GraphRecipe<Key>>();
        rows.add(new GraphRecipe<>("a", "a", List.of(), huge));
        rows.add(new GraphRecipe<>("b", "b", List.of(), huge));
        huge.put(new Key(2048), 1L);
        rows.add(new GraphRecipe<>("c", "c", List.of(), huge));
        check(rows, 1);
        System.out.println("Random order comparisons passed, observed " + deferred + " strict improvements");
    }
}
