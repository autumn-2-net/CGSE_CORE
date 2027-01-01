// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Independent algorithms below equivalent views must keep the same public share. */
public final class AnytimeGroupServiceTest {
    private static final int TOTAL = 4096;
    private static final int BATCH = 32;

    public static void main(String[] args) {
        int direct = firstVisit(0);
        if (direct != BATCH) throw new AssertionError("Lost the initial leaf visit");
        int external = peerWork(0, true, 1, 1);
        int focused = peerWork(1, false, 1, 1);
        int catchUp = peerWork(1, false, 1, BATCH);
        var errors = new StringBuilder();
        compare(errors, "batching", focused, peerWork(1, false, BATCH, 1), BATCH);
        for (int n : new int[]{1, 3, 7}) {
            compare(errors, "wrappers " + n, direct, firstVisit(n), 0);
            compare(errors, "external focus, views " + n, external, peerWork(n, true, 1, 1), 1);
            compare(errors, "catch-up, views " + n, catchUp, peerWork(n, false, 1, BATCH), BATCH);
        }
        if (!errors.isEmpty()) throw new AssertionError(errors.toString());
    }

    private static void compare(StringBuilder errors, String name, int expected, int actual, int tolerance) {
        if (Math.abs(actual - expected) > tolerance)
            errors.append(name).append(" changed ").append(expected).append(" to ").append(actual).append('\n');
    }

    private static int firstVisit(int depth) {
        var budget = new PlanningBudget(0, TOTAL, () -> false);
        var queue = new AnytimeQueue(budget);
        queue.add("first", BATCH * PlanningBudget.WORK_SCALE, 0);
        queue.add("second", BATCH * PlanningBudget.WORK_SCALE, 0);
        var wrappers = new AnytimeQueue.Turn[depth];
        for (int i = 0; i < depth; i++) {
            var layer = new AnytimeQueue(budget);
            layer.add("relay");
            wrappers[i] = layer.select().begin();
        }
        try (var leaf = queue.select().begin()) {
            do budget.charge(1); while (!leaf.yielded());
        } finally {
            for (int i = depth - 1; i >= 0; i--) wrappers[i].close();
        }
        return Math.toIntExact(budget.searchWork());
    }

    // The same three independent continuations can run directly or through
    // any of several equivalent views. As in CountViewSearch, a view can
    // make several child visits before returning the turn to its caller.
    private static int peerWork(int views, boolean externalFocus, int batch, int peerCost) {
        var budget = new PlanningBudget(0, TOTAL, () -> false);
        var root = new AnytimeQueue(budget);
        var peer = root.add("peer");
        long estimate = batch * PlanningBudget.WORK_SCALE;
        root.add("family", estimate, 0);
        var variants = AnytimeQueue.variants(budget);
        for (int v = 0; v < views; v++) variants.add(v, estimate, 0);
        var children = new AnytimeQueue[Math.max(1, views)];
        for (int i = 0; i < children.length; i++) {
            children[i] = new AnytimeQueue(budget);
            for (int j = 0; j < 3; j++) children[i].add(j);
        }
        int spent = 0;
        while (budget.searchWork() < TOTAL) {
            var selected = root.select();
            try (var outer = selected.begin()) {
                if (selected == peer) {
                    if (externalFocus) outer.focus();
                    int work = Math.min(peerCost, TOTAL - (int) budget.searchWork());
                    budget.charge(work);
                    spent += work;
                    continue;
                }
                var view = variants.select();
                try (var inner = view == null ? null : view.begin()) {
                    var owner = inner == null ? outer : inner;
                    var queue = children[view == null ? 0 : (int) view.key()];
                    if (!externalFocus) owner.focus();
                    do {
                        try (var child = queue.select().begin()) { budget.charge(1); }
                    } while (!owner.yielded() && budget.searchWork() < TOTAL);
                }
            }
        }
        if (spent == 0 || spent == TOTAL || budget.searchWork() != TOTAL)
            throw new AssertionError("Starvation or lost work");
        return spent;
    }
}
