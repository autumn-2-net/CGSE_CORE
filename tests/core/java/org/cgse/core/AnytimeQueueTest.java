// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.CountDownLatch;
import java.util.concurrent.FutureTask;

/** Scheduling must not spend, donate, reserve or partition the work allowance. */
public final class AnytimeQueueTest {
    public static void main(String[] args) throws Exception {
        String reference = schedule(100_000);
        for (int n : new int[]{1, 2, 3, 7, 8, 9, 15, 16, 17, 127, 128, 129, 1023, 1024, 1025, 4096, 16384})
            if (!reference.startsWith(schedule(n))) throw new AssertionError("budget changed prefix " + n);
        exclusivity();
        nested();
        donated();
        delegated();
        cancellation();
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
                if (exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT ||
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
        var delayed = new FutureTask<Void>(() -> {
            try (var turn = tree.delegated(4L * unit)) {
                ready.countDown();
                exit.await();
                if (budget.yieldRequested()) throw new AssertionError("foreign service in worker slice");
                budget.charge(3);
                try (var child = tree.delegated(unit)) {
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
            try (var inline = tree.delegated(2L * unit)) {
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
                budget.charge(1);
                if (!b.yielded() || !budget.yieldRequested()) throw new AssertionError("ignored ancestor");
            }
            if (!budget.yieldRequested() || !a.yielded()) throw new AssertionError("lost ancestor");
        }
        if (budget.yieldRequested() || budget.searchWork() != 2 || inner.select() != paid ||
                root.select() != outer) throw new AssertionError("dirty worker or double charge");
        paid.release();
        outer.release();
    }

    private static void cancellation() {
        var budget = new PlanningBudget(0, 1, () -> false);
        var queue = new AnytimeQueue(budget);
        var ticket = queue.add("cancel");
        try (var turn = queue.select().begin()) {
            budget.cancel();
            budget.check();
            throw new AssertionError("ignored cancellation");
        } catch (java.util.concurrent.CancellationException expected) {
            if (queue.select() != ticket || budget.searchWork() != 0) throw new AssertionError("leak");
            ticket.finish();
        }
    }
}
