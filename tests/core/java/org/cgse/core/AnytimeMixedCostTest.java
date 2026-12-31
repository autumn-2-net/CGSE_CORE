// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;

/** A partially advanced child minimum must not turn a short visit into an extra discount. */
public final class AnytimeMixedCostTest {
    private static final int SERVICE = 30000;
    private static final int EXPENSIVE = 31;
    private enum Path { DIRECT, WRAPPED, DONATED }

    public static void main(String[] args) {
        for (int focus : new int[]{0, 1, 4}) {
            for (int quantum : new int[]{1, 8, 64}) {
                for (var path : Path.values()) {
                    check(focus, quantum, false, path);
                    check(focus, quantum, true, path);
                }
            }
        }
    }

    private static void check(int focus, int quantum, boolean expensiveFirst, Path path) {
        var b = new PlanningBudget(0, SERVICE + quantum + EXPENSIVE, () -> false);
        var parent = new AnytimeQueue(b);
        var family = parent.add("family", quantum * PlanningBudget.WORK_SCALE, 0);
        parent.add("peer");
        var children = new AnytimeQueue(b);
        children.add(expensiveFirst ? 1 : 0);
        children.add(expensiveFirst ? 0 : 1);
        var wrapper = new AnytimeQueue(b);
        wrapper.add("wrapper");
        var visit = new PlanningBudget.Visit(quantum, Long.MAX_VALUE);
        int[] spent = new int[3];
        int total = 0;
        while (total < SERVICE) {
            var selected = parent.select();
            try (var window = visit.begin(b); var owner = selected.begin()) {
                if (selected != family) {
                    spent[2]++;
                    total++;
                    b.check();
                    continue;
                }
                if (focus != 0) owner.focus(focus);
                var route = path == Path.DONATED ? owner.route() : null;
                if (route != null) owner.close(); // Deliver after the issuing visit has ended.
                try (var loan = route == null ? null : route.enter(Long.MAX_VALUE);
                     var shell = path == Path.DIRECT ? null : wrapper.select().begin()) {
                    do {
                        var child = children.select();
                        try (var step = child.begin()) {
                            int id = (int) child.key();
                            int amount = id == 0 ? 1 : EXPENSIVE;
                            spent[id] += amount;
                            total += amount;
                            b.charge(amount);
                        }
                    } while (!b.yieldRequested());
                }
            }
        }
        // Equal leaf clocks advance once per pair of service units.
        // The family preference is a cap on that clock, applied only once.
        int peer = total / (1 + Math.max(2, focus));
        if (Math.abs(spent[0] - spent[1]) > EXPENSIVE || Math.abs(spent[2] - peer) > quantum + EXPENSIVE
                || b.searchWork() != total)
            throw new AssertionError(path + " focus=" + focus + ", slice=" + quantum + ", service="
                    + Arrays.toString(spent) + ", peer expected around " + peer);
    }
}
