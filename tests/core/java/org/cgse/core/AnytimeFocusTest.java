// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.Executors;

/** Compare observable service of equivalent encodings, including off-thread donations. */
public final class AnytimeFocusTest {
    public static void main(String[] args) throws Exception {
        for (int views : new int[]{1, 3, 7}) {
            share(views, false, false, false);
            share(views, true, true, false);
            share(views, false, true, true);
            uncharged(views, false);
            uncharged(views, true);
        }
        fractional();
        delegated();
    }

    private static void share(int count, boolean wrap, boolean repeat, boolean migrate) throws Exception {
        var budget = new PlanningBudget(0, 1800, () -> false);
        var root = new AnytimeQueue(budget);
        var family = root.add("group");
        root.add("ordinary");
        var wrapper = new AnytimeQueue(budget);
        wrapper.add("relay");
        var views = AnytimeQueue.variants(budget);
        var tickets = new AnytimeQueue.Ticket[count];
        for (int i = 0; i < count; i++) tickets[i] = views.add(i);
        var worker = Executors.newSingleThreadExecutor();
        int visits = 0;
        try {
            for (int i = 0; i < 1800; i++) {
                if (i == 600 || i == 1200) {
                    if (visits != 2 * i / 3) throw new AssertionError("View or parking skew " + count + "/" + visits);
                    for (int k = 1; k < count; k++) tickets[k].ready(i == 1200);
                }
                var selected = root.select();
                AnytimeQueue.Route route;
                try (var parent = selected.begin()) {
                    if (selected != family) {
                        budget.charge(1);
                        continue;
                    }
                    visits++;
                    if (repeat) parent.focus();
                    if (!migrate) {
                        try (var relay = wrap ? wrapper.select().begin() : null;
                             var view = views.select().begin()) {
                            view.focus();
                            budget.charge(1);
                        }
                        continue;
                    }
                    route = parent.route();
                }
                worker.submit(() -> {
                    try (var receipt = route.enter(PlanningBudget.WORK_SCALE);
                         var view = views.select().begin()) {
                        view.focus();
                        budget.charge(1);
                    }
                }).get();
            }
        } finally {
            worker.shutdownNow();
        }
        if (visits != 1200 || budget.searchWork() != 1800)
            throw new AssertionError("views=" + count + " wrap=" + wrap + " remote=" + migrate + " visits=" + visits);
    }

    // A leaf may just observe a dependency change. It owes one transition
    // of service through any number of wrappers, even with a focused owner.
    private static void uncharged(int count, boolean migrate) throws Exception {
        var budget = new PlanningBudget(0, 1, () -> false);
        var root = new AnytimeQueue(budget);
        var group = root.add("group");
        root.add("peer");
        var views = AnytimeQueue.variants(budget);
        for (int i = 0; i < count; i++) views.add(i);
        var worker = Executors.newSingleThreadExecutor();
        int visits = 0;
        try {
            for (int i = 0; i < 300; i++) {
                var selected = root.select();
                AnytimeQueue.Route route;
                try (var parent = selected.begin()) {
                    if (selected != group) continue;
                    parent.focus();
                    visits++;
                    if (!migrate) {
                        try (var view = views.select().begin()) { view.focus(); }
                        continue;
                    }
                    route = parent.route();
                }
                worker.submit(() -> {
                    try (var parent = route.enter(1); var view = views.select().begin()) {
                        view.focus();
                    }
                }).get();
            }
        } finally {
            worker.shutdownNow();
        }
        if (visits != 200 || budget.searchWork() != 0 || budget.compilationWork() != 0)
            throw new AssertionError("Uncharged transition skew " + count + "/" + migrate + "/" + visits);
    }

    private static void fractional() {
        var budget = new PlanningBudget(0, 3000, () -> false);
        var root = new AnytimeQueue(budget);
        var group = root.add("group");
        root.add("peer");
        var views = AnytimeQueue.variants(budget);
        views.add(1);
        views.add(2);
        int visits = 0;
        double expected = 0;
        for (int i = 0; i < 3000; i++) {
            var selected = root.select();
            try (var parent = selected.begin()) {
                if (selected != group) budget.charge(1);
                else try (var child = views.select().begin()) {
                    long weight = i < 1500 ? 32 : 17 + (visits & 1);
                    parent.focus(weight);
                    child.focus(weight);
                    budget.charge(1);
                    visits++;
                    expected += 1.0 / weight;
                }
            }
            if (Math.abs(expected - (i + 1 - visits)) > 1.000001)
                throw new AssertionError("Lost fractional service at " + i);
        }
        if (budget.searchWork() != 3000) throw new AssertionError("Discounted actual work");
    }

    // The owner preference travels with dispatch, even if all suppliers
    // start after the owner parks and a later lease sees a different peer set.
    private static void delegated() throws Exception {
        var budget = new PlanningBudget(0, 600, () -> false);
        var root = new AnytimeQueue(budget);
        var family = root.add("fork");
        var peer = root.add("ordinary");
        var workers = Executors.newFixedThreadPool(2);
        int forks = 0;
        try {
            for (int i = 0; i < 300; i++) {
                var selected = root.select();
                AnytimeQueue.Route route;
                try (var turn = selected.begin()) {
                    if (selected == peer) {
                        budget.charge(2);
                        continue;
                    }
                    forks++;
                    turn.focus();
                    route = turn.route();
                }
                peer.ready(false);
                root.select().release();
                peer.ready(true);
                Runnable work = () -> {
                    try (var loan = route.enter(PlanningBudget.WORK_SCALE)) { budget.charge(1); }
                };
                var a = workers.submit(work);
                var b = workers.submit(work);
                a.get();
                b.get();
            }
        } finally {
            workers.shutdownNow();
        }
        if (forks != 200 || budget.searchWork() != 600) throw new AssertionError("Donation share " + forks);
    }
}
