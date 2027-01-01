// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** A single expensive step may be the whole interval between a park and a wake. */
public final class AnytimeAdmissionTest {
    private static final int EXPENSIVE = 2048;

    public static void main(String[] args) {
        for (String path : args.length == 0 ?
                new String[]{"direct", "nested", "donated", "variants", "external", "focus"} : args)
            for (boolean arrival : new boolean[]{false, true})
                for (boolean held : new boolean[]{false, true})
                    for (boolean peer : new boolean[]{false, true}) balance(path, arrival, held, peer);
        overshoot();
    }

    private static void balance(String path, boolean arrival, boolean held, boolean peer) {
        var budget = new PlanningBudget(0, 2 * EXPENSIVE + 60, () -> false);
        var queue = path.equals("variants") ? AnytimeQueue.variants(budget) : new AnytimeQueue(budget);
        var wrapper = new AnytimeQueue(budget);
        wrapper.add("outer");
        var busy = held ? queue.add("leased") : null;
        var first = queue.add(0);
        var second = peer ? queue.add(1) : null;
        var late = arrival ? null : queue.add(2);
        if (late != null) late.ready(false);
        if (held && queue.select() != busy) throw new AssertionError("missing lease");
        visit(queue, wrapper, first, budget, path);
        if (peer) visit(queue, wrapper, second, budget, path);
        // No intervening select() to update the old minimum.
        if (arrival) late = queue.add(2);
        else late.ready(true);
        int[] hits = new int[3];
        for (int i = 0; i < 60; i++) {
            var ticket = queue.select();
            try (var turn = ticket.begin()) {
                hits[(int) ticket.key()]++;
                budget.charge(1);
            }
        }
        if (held) busy.release();
        int expected = peer ? 20 : 30;
        if (hits[0] != expected || hits[1] != (peer ? expected : 0) || hits[2] != expected ||
                budget.searchWork() != (peer ? 2 : 1) * EXPENSIVE + 60)
            throw new AssertionError(path + " arrival=" + arrival + " busy=" + held + " peer=" + peer +
                    " visits=" + java.util.Arrays.toString(hits));
    }

    private static void visit(AnytimeQueue queue, AnytimeQueue wrapper, AnytimeQueue.Ticket expected,
                              PlanningBudget budget, String path) {
        var ticket = queue.select();
        if (ticket != expected) throw new AssertionError("competitor skipped");
        if (path.equals("external")) {
            ticket.release();
            budget.charge(EXPENSIVE);
            ticket.account(EXPENSIVE * PlanningBudget.WORK_SCALE);
            return;
        }
        try (var outer = path.equals("nested") ? wrapper.select().begin() : null;
             var owner = ticket.begin()) {
            if (path.equals("focus")) owner.focus(4);
            if (path.equals("donated")) {
                var route = owner.route();
                owner.close();
                try (var worker = route.enter(Long.MAX_VALUE)) { budget.charge(EXPENSIVE); }
            } else budget.charge(EXPENSIVE);
        }
    }

    private static void overshoot() {
        var budget = new PlanningBudget(0, 2 * EXPENSIVE, () -> false);
        var queue = new AnytimeQueue(budget);
        var old = queue.add("paid");
        var other = queue.add("waiting");
        try (var turn = queue.select().begin()) { budget.charge(EXPENSIVE); }
        old.ready(false);
        try (var turn = queue.select().begin()) { budget.charge(1); }
        old.ready(true);
        if (queue.select() != other) throw new AssertionError("Wake erased paid overshoot");
        try (var turn = other.begin()) {
            budget.charge(EXPENSIVE - 2);
            if (turn.yielded()) throw new AssertionError("Lost peer credit");
            budget.charge(1);
            if (!turn.yielded()) throw new AssertionError("Extra historical credit");
        }
    }
}
