// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.Executors;
import java.util.concurrent.FutureTask;

/** Scheduling must not spend, donate, reserve or partition the work allowance. */
public final class AnytimeQueueTest {
    public static void main(String[] args) throws Exception {
        String reference = schedule(100_000);
        for (int n : new int[]{1, 2, 3, 7, 8, 9, 15, 16, 17, 127, 128, 129, 1023, 1024, 1025, 4096, 16384})
            if (!reference.startsWith(schedule(n))) throw new AssertionError("budget changed prefix " + n);
        sharedService();
        initialProbe();
        exclusivity();
        nested();
        donated();
        delegated();
        for (boolean delayed : new boolean[]{false, true}) routedLeaves(delayed);
        parkedVisit();
        fractionalService(false);
        fractionalService(true);
        for (int quantum : new int[]{1, 7, 64}) {
            scheduler(quantum, false);
            scheduler(quantum, true);
        }
        partition();
        cancellation();
    }

    // The initial probe must make progress under contention. It cannot
    // buy work, keep priority after yielding, or starve a competing task.
    private static void initialProbe() {
        var budget = new PlanningBudget(0, 1024, () -> false);
        var queue = new AnytimeQueue(budget);
        var family = queue.add("setup");
        queue.add("independent");
        var nested = new AnytimeQueue(budget);
        var probe = nested.add("probe");
        nested.add("search");
        int setups = 0, other = 0, siblings = 0, after = 0;
        for (int i = 0; i < 256; i++) {
            var selected = queue.select();
            try (var parent = selected.begin()) {
                if (selected == family) {
                    var task = nested.select();
                    try (var cursor = task.begin()) {
                        if (task == probe && i < 128) {
                            cursor.focus();
                            setups++;
                        } else if (i < 128) siblings++;
                        else if (task == probe) after++;
                        else after--;
                        budget.charge(4);
                    }
                } else {
                    if (i < 128) other++;
                    budget.charge(4);
                }
            }
        }
        if (budget.searchWork() != 1024 || setups <= siblings || siblings == 0 || other == 0 || Math.abs(after) > 1)
            throw new AssertionError("Lost service or retained priority " + setups + "/" + siblings + "/" + other + "/" + after);
    }

    private static String schedule(int limit) {
        var budget = new PlanningBudget(0, limit, () -> false);
        var queue = new AnytimeQueue(budget);
        var cheap = queue.add("a");
        var expensive = queue.add("b");
        var asleep = queue.add("c");
        var visits = new StringBuilder();
        asleep.ready(false);
        long cost = 0, first = 0, second = 0, late = 0;
        for (int i = 0; i < 16384; i++) {
            if (i == 1024) asleep.ready(true);
            if (i == 2048) asleep.finish();
            var ticket = queue.select();
            try (var turn = ticket.begin()) {
                if (ticket == expensive) {
                    budget.charge(9);
                    cost += 144;
                    second += 144;
                } else {
                    int ticks = budget.operation(PlanningBudget.Operation.SCAN, 0);
                    cost += ticks;
                    if (ticket == cheap) first += ticks;
                    else late += ticks;
                    turn.progress();
                }
                visits.append(ticket.key());
            } catch (PlanningBudget.Exhausted exhausted) {
                if (exhausted.limit() != PlanningStatus.Stop.SEARCH_LIMIT ||
                        budget.searchWork() <= limit || PlanningBudget.units(cost) > limit)
                    throw new AssertionError("unearned rejection");
                return visits.toString();
            }
            if (Math.abs(first - second) > 144) throw new AssertionError("starvation");
        }
        if (late == 0 || late >= 4096 || budget.searchWork() != PlanningBudget.units(cost))
            throw new AssertionError("cost or wake credit");
        return visits.toString();
    }

    // Independent child frontiers compete directly with other leaves.
    // Each visit still pays in full. When two children leave there must be
    // no leftover priority on the next turn or starvation of the main path.
    private static void sharedService() {
        int independent = exerciseFamily(false, false);
        if (independent != exerciseFamily(false, true)) throw new AssertionError("A wrapper diluted child service");
        int alternatives = exerciseFamily(true, true);
        if (independent != 96 || alternatives != 64)
            throw new AssertionError("Expected three independent leaves or one shared view: " +
                    independent + "/" + alternatives);
        leafService(false);
        leafService(true);
        if (focusedVisits(false) != focusedVisits(true))
            throw new AssertionError("A relay amplified a leaf preference");
    }

    // Five actual cursors at three depths, including an expensive
    // indivisible operation. No sibling should pay for that overshoot.
    private static void leafService(boolean relay) {
        var budget = new PlanningBudget(0, 100_000, () -> false);
        var root = new AnytimeQueue(budget);
        var nested = new AnytimeQueue(budget);
        var wrapper = new AnytimeQueue(budget);
        var deep = new AnytimeQueue(budget);
        root.add(0);
        var group = root.add("group");
        wrapper.add("relay");
        nested.add(1);
        var branch = nested.add("branch");
        for (int i = 2; i < 5; i++) deep.add(i);
        int[] costs = { 1, 7, 3, 13, 2 };
        int[] spent = new int[costs.length];
        for (int i = 0; i < 4096; i++) {
            var a = root.select();
            try (var outer = a.begin();
                 var pass = relay && a == group ? wrapper.select().begin() : null) {
                var b = a == group ? nested.select() : null;
                try (var inner = b == null ? null : b.begin()) {
                    var c = b == branch ? deep.select() : null;
                    try (var leaf = c == null ? null : c.begin()) {
                        int id = (int) (c != null ? c : b != null ? b : a).key();
                        spent[id] += costs[id];
                        budget.charge(costs[id]);
                    }
                }
            }
            int low = Integer.MAX_VALUE, high = 0, total = 0;
            for (int amount : spent) {
                low = Math.min(low, amount);
                high = Math.max(high, amount);
                total += amount;
            }
            if (high - low > 13 || budget.searchWork() != total)
                throw new AssertionError("Grouped service " + java.util.Arrays.toString(spent));
        }
    }

    private static int focusedVisits(boolean repeat) {
        var budget = new PlanningBudget(0, 10_000, () -> false);
        var root = new AnytimeQueue(budget);
        var a = root.add("group");
        root.add("peer");
        var children = new AnytimeQueue(budget);
        children.add("leaf");
        int n = 0;
        for (int i = 0; i < 256; i++) {
            var ticket = root.select();
            try (var parent = ticket.begin()) {
                if (ticket == a) {
                    if (repeat) parent.focus();
                    try (var leaf = children.select().begin()) {
                        leaf.focus();
                        budget.charge(8);
                        n++;
                    }
                } else budget.charge(8);
            }
        }
        if (n <= 128 || n == 256 || budget.searchWork() != 2048)
            throw new AssertionError("Unfair preference " + n);
        return n;
    }

    private static int exerciseFamily(boolean variants, boolean wrap) {
        var budget = new PlanningBudget(0, 768, () -> false);
        var queue = new AnytimeQueue(budget);
        var family = queue.add("decomposed");
        var peer = queue.add("main");
        var wrapper = new AnytimeQueue(budget);
        wrapper.add("relay");
        var children = variants ? AnytimeQueue.variants(budget) : new AnytimeQueue(budget);
        children.add("first");
        var second = children.add("second");
        var third = children.add("third");
        int a = 0, b = 0, early = 0, retiredSkew = 0;
        for (int i = 0; i < 256; i++) {
            if (i == 128) {
                early = a;
                retiredSkew = a - b;
                second.finish();
                third.ready(false);
            }
            var choice = queue.select();
            try (var turn = choice.begin()) {
                if (choice == family) {
                    try (var relay = wrap ? wrapper.select().begin() : null;
                         var child = children.select().begin()) {
                        budget.charge(3);
                    }
                    a++;
                } else {
                    if (choice != peer) throw new AssertionError("Missing independent ticket");
                    budget.charge(3);
                    b++;
                }
            }
            if (budget.searchWork() != 3L * (i + 1)) throw new AssertionError("Lost shared work");
            if ((variants || i >= 128) && Math.abs(a - b - retiredSkew) > 1)
                throw new AssertionError("Inactive children or equivalent views kept extra priority");
        }
        try {
            budget.charge(1);
            throw new AssertionError("Weight increased the request budget");
        } catch (PlanningBudget.Exhausted exhausted) {
            if (exhausted.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw exhausted;
        }
        return early;
    }

    private static void exclusivity() throws Exception {
        var budget = new PlanningBudget(0, 4096, () -> false);
        var queue = new AnytimeQueue(budget);
        var slow = queue.add("large");
        var fast = queue.add("small");
        var first = queue.select();
        var second = queue.select();
        if (first != slow || second != fast || queue.select() != null) throw new AssertionError("double lease");
        second.release();
        var start = new CountDownLatch(1);
        var done = new CountDownLatch(1);
        var worker = new FutureTask<Void>(() -> {
            try (var turn = first.begin()) {
                start.countDown();
                done.await();
                if (turn.yielded()) throw new AssertionError("charged sibling");
                budget.charge(1);
                if (!turn.yielded()) throw new AssertionError("missed service");
            }
            return null;
        });
        new Thread(worker).start();
        start.await();
        try (var turn = queue.select().begin()) {
            budget.charge(200);
            if (queue.select() != null) throw new AssertionError("active cursor leased");
        } finally {
            done.countDown();
        }
        worker.get();
        if (queue.select() != slow) throw new AssertionError("cross-worker clock");
        try (var turn = slow.begin()) {
            budget.charge(198);
            if (turn.yielded()) throw new AssertionError("lost cursor credit");
            budget.charge(1);
            if (!turn.yielded()) throw new AssertionError("ignored peer");
            slow.finish();
        }
        fast.finish();
        if (queue.select() != null || budget.searchWork() != 400) throw new AssertionError("retirement");
    }

    private static void donated() throws Exception {
        var budget = new PlanningBudget(0, 32, () -> false);
        var queue = new AnytimeQueue(budget);
        var split = queue.add("donor");
        var main = queue.add("receiver");
        var child = new FutureTask<Long>(() -> {
            long mark = budget.serviceTicks();
            budget.charge(10);
            return budget.serviceTicks() - mark;
        });
        try (var turn = queue.select().begin()) {
            new Thread(child).start();
            budget.charge(1);
            split.account(child.get());
        }
        if (queue.select() != main) throw new AssertionError("lost remote debit");
        try (var turn = main.begin()) {
            budget.charge(10);
            if (turn.yielded()) throw new AssertionError("remote work lost on close");
            budget.charge(1);
            if (!turn.yielded() || budget.searchWork() != 22) throw new AssertionError("double accounting");
        }
    }

    private static void delegated() throws Exception {
        var budget = new PlanningBudget(0, 32, () -> false);
        var queue = new AnytimeQueue(budget);
        int unit = PlanningBudget.WORK_SCALE;
        var tree = queue.add("tree", 5L * unit, 0);
        var peer = queue.add("peer");
        var ready = new CountDownLatch(1);
        var exit = new CountDownLatch(1);
        var route = new AnytimeQueue.Route(tree, null);
        var delayed = new FutureTask<Void>(() -> {
            try (var turn = route.enter(4L * unit)) {
                ready.countDown();
                exit.await();
                if (budget.yieldRequested()) throw new AssertionError("foreign service in worker slice");
                budget.charge(3);
                try (var child = route.enter(unit)) {
                    budget.charge(1);
                    if (!child.yielded()) throw new AssertionError("lost nested slice");
                }
                if (!turn.yielded()) throw new AssertionError("unbounded worker");
            }
            if (budget.yieldRequested()) throw new AssertionError("leaked worker turn");
            return null;
        });
        try (var owner = queue.select().begin()) {
            new Thread(delayed).start();
            ready.await();
            try (var inline = route.enter(2L * unit)) {
                budget.charge(2);
                if (!inline.yielded() || owner.yielded()) throw new AssertionError("wrong inline boundary");
            }
            budget.charge(3);
            if (!owner.yielded()) throw new AssertionError("lost local work");
        } finally { exit.countDown(); }
        delayed.get();
        if (queue.select() != peer) throw new AssertionError("lost owner turn");
        try (var turn = peer.begin()) {
            budget.charge(8);
            if (turn.yielded()) throw new AssertionError("lost delegated service");
            budget.charge(1);
            if (!turn.yielded() || budget.searchWork() != 18) throw new AssertionError("duplicate service");
        }
    }

    // A worker can enter a borrowed branch inline or after the dispatcher
    // has left. Equal leaf work buys equal service in both cases.
    private static void routedLeaves(boolean delayed) throws Exception {
        var budget = new PlanningBudget(0, 300, () -> false);
        var root = new AnytimeQueue(budget);
        var family = root.add("fork");
        root.add("peer");
        var children = new AnytimeQueue(budget);
        children.add("left");
        children.add("right");
        int visits = 0;
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 90; i++) {
                var pick = root.select();
                Runnable fork;
                try (var turn = pick.begin()) {
                    if (pick != family) {
                        budget.charge(3);
                        continue;
                    }
                    visits++;
                    var route = turn.route();
                    fork = () -> {
                        try (var loan = route.enter(3L * PlanningBudget.WORK_SCALE);
                             var leaf = children.select().begin()) {
                            budget.charge(3);
                        }
                    };
                    if (!delayed) fork.run();
                }
                if (delayed) worker.submit(fork).get();
            }
        } finally {
            worker.shutdownNow();
        }
        if (visits != 60 || budget.searchWork() != 270)
            throw new AssertionError("Subtree charged as one leaf " + delayed + "/" + visits);
    }

    private static void parkedVisit() {
        var budget = new PlanningBudget(0, 100, () -> false);
        var queue = new AnytimeQueue(budget);
        var receiver = queue.add("receiver", 1000, 0);
        try (var turn = queue.select().begin()) {
            budget.charge(1);
            if (turn.yielded()) throw new AssertionError("Premature retirement");
            receiver.ready(false);
            if (!turn.yielded() || budget.continueTurn()) throw new AssertionError("Resumed parked cursor");
        }
        if (queue.select() != null) throw new AssertionError("Parked receiver still runnable");
        receiver.ready(true);
        try (var turn = queue.select().begin()) {
            if (turn.yielded()) throw new AssertionError("Stale parking signal");
        }
    }

    private static void fractionalService(boolean wrapped) {
        var budget = new PlanningBudget(0, 5000, () -> false);
        var queue = new AnytimeQueue(budget);
        var relay = new AnytimeQueue(budget);
        relay.add("proxy");
        var shortSteps = queue.add("split");
        queue.add("whole");
        int share = 0;
        for (int i = 0; i < 300; i++) {
            var pick = queue.select();
            try (var turn = pick.begin()) {
                turn.focus(3L * PlanningBudget.WORK_SCALE);
                try (var leaf = wrapped && pick == shortSteps ? relay.select().begin() : null) {
                    if (leaf != null) leaf.focus(3L * PlanningBudget.WORK_SCALE);
                    int cost = pick == shortSteps ? 1 : 3;
                    share += pick == shortSteps ? cost : -cost;
                    budget.charge(cost);
                }
            }
            if (Math.abs(share) > 3) throw new AssertionError("Lost sub-tick service " + share);
        }
    }

    private static void nested() {
        var budget = new PlanningBudget(0, 80, () -> false);
        var root = new AnytimeQueue(budget);
        var outer = root.add("outer", 32, 0);
        var inner = new AnytimeQueue(budget);
        var paid = inner.add("previously visited", 1000, 16);
        var fresh = inner.add("new", 1000, 0);
        try (var a = root.select().begin()) {
            if (inner.select() != fresh) throw new AssertionError("lost measured service");
            try (var b = fresh.begin()) {
                budget.charge(1);
                if (budget.yieldRequested()) throw new AssertionError("early preemption");
                if (budget.forkRoom() != PlanningBudget.WORK_SCALE || b.route().grant() != PlanningBudget.WORK_SCALE)
                    throw new AssertionError("Donated beyond the effective visit " + budget.forkRoom());
                budget.charge(1);
                if (!b.yielded() || !budget.yieldRequested()) throw new AssertionError("ignored ancestor");
                if (budget.forkRoom() != 0 || b.route().grant() != 0)
                    throw new AssertionError("Spent visit gained a fresh transfer");
            }
            if (!budget.yieldRequested() || !a.yielded()) throw new AssertionError("lost ancestor");
        }
        if (budget.yieldRequested() || budget.searchWork() != 2 || inner.select() != paid ||
                root.select() != outer) throw new AssertionError("dirty worker or double charge");
        paid.release();
        outer.release();
    }

    /** A new queue turn or another account cannot restart the same worker visit. */
    private static void scheduler(int quantum, boolean switchAccounts) throws Exception {
        var first = new PlanningBudget(0, 10_000, () -> false);
        var second = switchAccounts ? first.independentSolve(() -> false) : first;
        var queue = new AnytimeQueue(second);
        queue.add("nested", (quantum + 3L) * PlanningBudget.WORK_SCALE, 0);
        try (var scheduler = new PlanningScheduler(1, 2, quantum, Long.MAX_VALUE)) {
            var done = scheduler.submit(new PlanningScheduler.Work<Boolean>() {
                int visits;
                public boolean advance(PlanningScheduler.Slice slice) {
                    if (!slice.nextUncharged() || first.yieldRequested())
                        throw new AssertionError("no progress at start of visit");
                    if (++visits > 1) {
                        // Uncharged callbacks may switch accounts, but still share the call count.
                        for (int i = 1; i < quantum; i++)
                            if (!slice.withBudget(second).nextUncharged()) throw new AssertionError("short visit");
                        if (slice.withBudget(second).nextUncharged()) throw new AssertionError("step reset");
                        return true;
                    }
                    if (quantum > 1) {
                        // One scan here and three on the other account cost one
                        // service unit in total. The hard ledgers stay separate.
                        first.operation(PlanningBudget.Operation.SCAN, 0);
                        first.compilationCharge(1);
                        first.dispatch();
                    }
                    var child = slice.withBudget(second);
                    if (quantum > 1) second.operations(PlanningBudget.Operation.SCAN, 0, 3);
                    int paid = 0;
                    try (var turn = queue.select().begin()) {
                        do {
                            second.charge(1);
                            paid++;
                        } while (second.continueTurn() && paid <= quantum);
                        if (paid != (quantum == 1 ? 1 : quantum - 3) ||
                                !turn.yielded() || !second.yieldRequested() || !first.yieldRequested())
                            throw new AssertionError("inner turn restarted the slice: " + paid);
                    }
                    if (slice.nextUncharged() || child.nextUncharged() || child.withBudget(first).nextUncharged())
                        throw new AssertionError("account restarted the slice");
                    return false;
                }

                public Boolean result() { return visits == 2 && !first.yieldRequested() && !second.yieldRequested(); }
            }, first);
            if (!done.get(5, TimeUnit.SECONDS)) throw new AssertionError("stale worker state");
            long inner = quantum == 1 ? 1 : quantum - 3;
            long outer = quantum == 1 ? 0 : 1;
            if (first.searchWork() != outer + (switchAccounts ? 0 : inner) ||
                    switchAccounts && second.searchWork() != inner + outer)
                throw new AssertionError("shared or duplicated search charge");
        }
    }

    /** A delayed partition starts a fresh visit on the executing worker. */
    private static void partition() throws Exception {
        var budget = new PlanningBudget(0, 100, () -> false);
        try (var scheduler = new PlanningScheduler(1, 2, 4, Long.MAX_VALUE)) {
            var job = scheduler.submit(new PlanningScheduler.Work<Boolean>() {
                CompletableFuture<List<Boolean>> pending;
                public boolean advance(PlanningScheduler.Slice slice) {
                    if (pending != null) return pending.isDone();
                    budget.charge(4);
                    pending = slice.fork(PlanningBudget.Phase.SOLVE, List.of(() -> {
                        budget.charge(3);
                        if (budget.yieldRequested()) throw new AssertionError("inherited parent visit");
                        budget.charge(1);
                        return budget.yieldRequested();
                    }));
                    return false;
                }
                public CompletableFuture<?> waitingFor() { return pending; }
                public Boolean result() { return pending.join().get(0) && !budget.yieldRequested(); }
            }, budget);
            if (!job.get(5, TimeUnit.SECONDS) || budget.searchWork() != 8)
                throw new AssertionError("lost or charged partition handoff");
        }
    }

    private static void cancellation() {
        var budget = new PlanningBudget(0, 1, () -> false);
        var queue = new AnytimeQueue(budget);
        var ticket = queue.add("cancel");
        try (var turn = queue.select().begin()) {
            budget.cancel();
            budget.charge(1);
            throw new AssertionError("ignored cancellation");
        } catch (java.util.concurrent.CancellationException expected) {
            if (queue.select() != ticket || budget.searchWork() != 0) throw new AssertionError("leak");
            ticket.finish();
        }
    }
}
