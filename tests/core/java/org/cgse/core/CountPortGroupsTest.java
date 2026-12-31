// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

public final class CountPortGroupsTest {
    private record Key(int number) {
        @Override public int hashCode() { return number % 11; }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static int id(CountPortGroups<Key> index, Map<Key, Long> ports, PlanningBudget budget) {
        int[] id = new int[1];
        boolean done;
        do {
            long started = budget.serviceTicks();
            done = CountFrontierChecks.visit(budget, 1, () -> (id[0] = index.label(ports, budget)) != 0);
            check(budget.serviceTicks() - started < 2L * PlanningBudget.WORK_SCALE, "Unbounded port comparison");
        } while (!done);
        return id[0];
    }

    public static void main(String[] args) {
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_000_000, cancelled::get);
        var groups = new CountPortGroups<Key>();
        var distinct = new HashSet<Integer>();
        for (int n : new int[]{0, 1, 5, 2048}) {
            var a = new LinkedHashMap<Key, Long>();
            var b = new LinkedHashMap<Key, Long>();
            for (int i = 0; i < n; i++) a.put(new Key(i), Long.MAX_VALUE - i);
            for (int i = n - 1; i >= 0; i--) b.put(new Key(i), Long.MAX_VALUE - i);
            int label = id(groups, a, budget);
            check(distinct.add(label), "Wrong arity");
            if (!a.isEmpty()) {
                var conflict = new LinkedHashMap<>(a);
                var end = new Key(n - 1);
                conflict.put(new Key(n - 1 + 11), conflict.remove(end));
                check(conflict.hashCode() == a.hashCode(), "Expected colliding input");
                check(distinct.add(id(groups, conflict, budget)), "Aliased an unequal row");
                var key = new CountPortKey(n, a.hashCode()).without(Map.entry(end, a.get(end)));
                var less = new LinkedHashMap<>(a);
                less.remove(end);
                check(key.equals(new CountPortKey(n - 1, less.hashCode())), "Projection bucket");
            }
            check(id(groups, b, budget) == label, "Order affected grouping");
            if (n == 2048) {
                check(!CountFrontierChecks.visit(budget, 1, () -> groups.label(b, budget) != 0), "Unexpected hit");
                cancelled.set(true);
                try {
                    groups.label(b, budget);
                    throw new AssertionError("Ignored cancellation");
                } catch (CancellationException expected) { }
            }
        }
    }
}
