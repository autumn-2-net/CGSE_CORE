// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

/** Several views can each be partway through a round of unequal child costs. */
public final class AnytimeViewRotationTest {
    private static final int LARGE = 31, WINDOW = 6000;

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int views : new int[]{1, 3, 7}) {
                for (int focus : new int[]{1, 4}) {
                    check(views, focus, null);
                    check(views, focus, worker);
                }
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static void check(int count, int focus, ExecutorService worker) throws Exception {
        var budget = new PlanningBudget(0, 3 * WINDOW + LARGE, () -> false);
        var root = new AnytimeQueue(budget);
        root.add("family");
        var peer = root.add("peer");
        var variants = AnytimeQueue.variants(budget);
        var active = new AnytimeQueue.Ticket[count];
        var children = new AnytimeQueue[count];
        for (int i = 0; i < count; i++) {
            active[i] = variants.add(i);
            children[i] = new AnytimeQueue(budget);
            children[i].add(1);
            children[i].add(LARGE);
        }

        int paid = 0, visits = 0;
        for (int phase = 1; phase <= 3; phase++) {
            for (int i = 1; i < count; i++) active[i].ready(phase != 2);
            int start = paid, external = 0;
            while (paid < phase * WINDOW) {
                var next = root.select();
                AnytimeQueue.Route receipt;
                AnytimeQueue queue;
                try (var owner = next.begin()) {
                    if (next == peer) {
                        paid++;
                        external++;
                        budget.charge(1);
                        continue;
                    }
                    owner.focus(focus);
                    var view = variants.select();
                    queue = children[(int) view.key()];
                    try (var encoding = view.begin()) {
                        if (worker == null || (++visits & 7) != 0) {
                            paid += visit(queue, budget);
                            continue;
                        }
                        receipt = encoding.route();
                    }
                }
                // Settle some visits on another worker after both leases return.
                paid += worker.submit(() -> {
                    try (var remote = receipt.enter(PlanningBudget.WORK_SCALE)) {
                        return visit(queue, budget);
                    }
                }).get(10, TimeUnit.SECONDS);
            }
            // There are two independent leaf clocks. The cap applies once,
            // with at most one uncompleted round per view at a window edge.
            int expected = (paid - start) / (1 + Math.max(2, focus));
            if (Math.abs(external - expected) > count * LARGE || budget.searchWork() != paid)
                throw new AssertionError("views=" + count + ", focus=" + focus + ", window=" + phase +
                        ", remote=" + (worker != null) + ", peer=" + external + ", expected=" + expected);
        }
    }

    private static int visit(AnytimeQueue queue, PlanningBudget budget) {
        var next = queue.select();
        try (var child = next.begin()) {
            int work = (int) next.key();
            budget.charge(work);
            return work;
        }
    }
}
