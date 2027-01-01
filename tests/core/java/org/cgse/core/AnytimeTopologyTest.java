// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Compare actual leaf service before and after grouping independent competitors. */
public final class AnytimeTopologyTest {
    public static void main(String[] args) throws Exception {
        for (int peers : new int[]{2, 3, 7}) {
            int[] flat = focused(peers, false, false);
            for (boolean delayed : new boolean[]{false, true}) {
                int[] nested = focused(peers, true, delayed);
                for (int i = 0; i <= peers; i++) {
                    if (Math.abs(flat[i] - nested[i]) > 1)
                        throw new AssertionError("Grouping changed focus " +
                                Arrays.toString(flat) + " vs " + Arrays.toString(nested));
                }
            }
        }
        leased(false);
        leased(true);
        parkedOwner();
        for (int depth : new int[]{0, 1, 3, 7}) relayCost(depth);
    }

    private static int[] focused(int peers, boolean grouped, boolean delayed) {
        int visits = 4096;
        var budget = new PlanningBudget(0, visits, () -> false);
        var root = new AnytimeQueue(budget);
        var focus = root.add(0);
        var children = grouped ? new AnytimeQueue(budget) : root;
        if (grouped) root.add("group");
        for (int i = 1; i <= peers; i++) children.add(i);
        int[] counts = new int[peers + 1];
        for (int i = 0; i < visits; i++) {
            var next = root.select();
            AnytimeQueue.Route route;
            try (var owner = next.begin()) {
                if (!grouped || next == focus) {
                    if (next == focus) owner.focus();
                    counts[(int) next.key()]++;
                    budget.charge(1);
                    continue;
                }
                if (!delayed) {
                    visit(children, counts, budget);
                    continue;
                }
                route = owner.route();
            }
            try (var worker = route.enter(PlanningBudget.WORK_SCALE)) {
                visit(children, counts, budget);
            }
        }
        for (int i = 1; i <= peers; i++) {
            if (counts[i] == 0 || counts[0] <= counts[i] + 1)
                throw new AssertionError("Starvation or lost focus " + Arrays.toString(counts));
        }
        if (budget.searchWork() != visits) throw new AssertionError("Focus changed actual cost");
        return counts;
    }

    private static void visit(AnytimeQueue children, int[] counts, PlanningBudget budget) {
        var leaf = children.select();
        try (var child = leaf.begin()) {
            counts[(int) leaf.key()]++;
            budget.charge(1);
        }
    }

    // While one child is busy off-thread the other two leaves share the worker.
    // After the receipt arrives, allow time to catch up, then check fresh windows.
    private static void leased(boolean grouped) throws Exception {
        int window = 600;
        var budget = new PlanningBudget(0, 4 * window + 1, () -> false);
        var root = new AnytimeQueue(budget);
        var children = grouped ? new AnytimeQueue(budget) : root;
        children.add(0);
        children.add(1);
        var group = grouped ? root.add("group") : null;
        root.add(2);
        var first = root.select();
        var leased = grouped ? children.select() : first;
        AnytimeQueue.Route route;
        try (var owner = grouped ? first.begin() : null) {
            route = grouped ? owner.route() : null;
        }
        var started = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var worker = Executors.newSingleThreadExecutor();
        try {
            var task = worker.submit(() -> {
                try (var receipt = route == null ? null : route.enter(PlanningBudget.WORK_SCALE);
                     var turn = leased.begin()) {
                    budget.charge(1);
                    started.countDown();
                    release.await();
                }
                return null;
            });
            for (int phase = 0; phase < 4; phase++) {
                if (phase == 0 && !started.await(10, TimeUnit.SECONDS)) throw new AssertionError("Worker stalled");
                if (phase == 1) {
                    release.countDown();
                    task.get(10, TimeUnit.SECONDS);
                }
                int[] counts = new int[3];
                for (int i = 0; i < window; i++) {
                    var next = root.select();
                    try (var owner = next.begin()) {
                        var leaf = next == group ? children.select() : next;
                        try (var child = leaf == next ? null : leaf.begin()) {
                            counts[(int) leaf.key()]++;
                            budget.charge(1);
                        }
                    }
                }
                if (phase == 1) {
                    // The worker paid once while the two other leaves each
                    // advanced window/2. Catch up only that difference.
                    int catchUp = window / 2 - 1;
                    int expected = (window - catchUp) / 3;
                    if (Math.abs(counts[2] - expected) > 1)
                        throw new AssertionError("Delayed service paid twice " + Arrays.toString(counts));
                    continue;
                }
                for (int i = 0; i < counts.length; i++) {
                    int expected = phase == 0 ? (i == 0 ? 0 : window / 2) : window / 3;
                    if (Math.abs(counts[i] - expected) > 1)
                        throw new AssertionError("grouped=" + grouped + " phase=" + phase + " " + Arrays.toString(counts));
                }
            }
            if (budget.searchWork() != 4 * window + 1) throw new AssertionError("Lost or duplicate work");
        } finally {
            release.countDown();
            worker.shutdownNow();
        }
    }

    private static void parkedOwner() {
        var budget = new PlanningBudget(0, 10, () -> false);
        var outer = new AnytimeQueue(budget);
        var owner = outer.add("owner", 10L * PlanningBudget.WORK_SCALE, 0);
        var child = new AnytimeQueue(budget);
        child.add("child");
        try (var a = outer.select().begin(); var b = child.select().begin()) {
            budget.charge(1);
            if (b.yielded()) throw new AssertionError("Wrapper changed the visit");
            owner.ready(false);
            if (!b.yielded() || budget.continueTurn()) throw new AssertionError("Child ignored parked ancestor");
        }
    }

    // A worker traverses every relay. A peer competes with the actual leaf
    // once, even when the leaf spends part of its turn on a real queue scan.
    private static void relayCost(int depth) {
        var budget = new PlanningBudget(0, 200, () -> false);
        var root = new AnytimeQueue(budget);
        long quantum = 2L * PlanningBudget.WORK_SCALE;
        var family = root.add("family", quantum, 0);
        root.add("peer", quantum, 0);
        var wrappers = new AnytimeQueue[depth];
        for (int i = 0; i < depth; i++) {
            wrappers[i] = new AnytimeQueue(budget);
            wrappers[i].add(i);
        }
        int familyVisits = 0;
        long start = budget.serviceTicks();
        for (int i = 0; i < 200; i++) {
            var ticket = root.select();
            try (var turn = ticket.begin()) {
                if (ticket == family) familyVisits++;
                descend(budget, wrappers, ticket == family ? depth : 0);
            }
        }
        if (familyVisits != 100 || budget.searchWork() != 200 ||
                budget.serviceTicks() - start != (400L + depth * 100L) * PlanningBudget.WORK_SCALE)
            throw new AssertionError("Relay accounting at depth " + depth + ": " + familyVisits);
    }

    private static void descend(PlanningBudget budget, AnytimeQueue[] wrappers, int depth) {
        if (depth > 0) {
            budget.relay();
            try (var turn = wrappers[depth - 1].select().begin()) {
                descend(budget, wrappers, depth - 1);
            }
        } else {
            budget.charge(1);
            if (budget.yieldRequested()) throw new AssertionError("Relay exhausted the leaf");
            budget.dispatch(1);
            if (!budget.yieldRequested()) throw new AssertionError("Scan not billed");
        }
    }
}
