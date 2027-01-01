// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Collections;
import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;

/** A lease does not pay for service. A donated visit still competes with the owner's peers. */
public final class AnytimeParallelLeaseTest {
    private static final int SCALE = PlanningBudget.WORK_SCALE;

    public static void main(String[] args) throws Exception {
        renewBeforeDrain(true);
        renewBeforeDrain(false);
        transfer(false);
        transfer(true);
        overlap(2);
        overlap(4);
        partialHandoff();
        var serial = wake(false);
        var parallel = wake(true);
        if (!serial.contains("w") || !serial.contains("n") || !serial.equals(parallel))
            throw new AssertionError("Unpaid lease delayed a wake or arrival: " + serial + " / " + parallel);
        for (boolean grouped : new boolean[]{false, true})
            for (boolean arrival : new boolean[]{false, true}) wakeAfterService(grouped, arrival);
        transientSibling(false);
        transientSibling(true);
        for (int enclosing : new int[]{-1, 0, 1}) delayedReceipt(enclosing);
        for (int workers : new int[]{1, 2}) {
            for (int views : new int[]{1, 3, 7}) {
                donated(workers, true, false, 1, 0, views);
                donated(workers, true, true, 3L * SCALE, 1, views);
            }
            for (boolean wrapped : new boolean[]{false, true}) {
                donated(workers, wrapped, false, 1, 0);
                donated(workers, wrapped, true, 1, 0);
                donated(workers, wrapped, true, 3L * SCALE, 0);
                donated(workers, wrapped, true, 3L * SCALE, 1);
                donated(workers, wrapped, true, 3L * SCALE, 3);
            }
        }
    }

    // The second slice of one independent algorithm must run before a
    // slower sibling releases its first lease. No extra order or permit.
    private static void renewBeforeDrain(boolean handoff) throws Exception {
        var budget = new PlanningBudget(0, 9, () -> false);
        var queue = new AnytimeQueue(budget);
        var fast = queue.add("fast");
        queue.add("slow");
        var started = new CountDownLatch(1);
        var renewed = new CountDownLatch(1);
        var results = new PlanChannel<String>(1);
        try (var scheduler = new PlanningScheduler(2, 1, 4, Long.MAX_VALUE)) {
            var job = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                PlanningWave pending;
                int calls;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (pending != null) return true;
                    pending = queue.stream(slice, results, t -> true, (ticket, signal) -> {
                        if (ticket != fast) {
                            budget.charge(1);
                            started.countDown();
                            await(renewed);
                            if (budget.workerYieldRequested() != handoff)
                                throw new AssertionError("Wrong preemption for handoff=" + handoff);
                            return;
                        }
                        await(started);
                        budget.charge(4);
                        if (++calls == 2) {
                            if (handoff) signal.requestOwner();
                            else signal.stopRenewals();
                            renewed.countDown();
                        }
                    });
                    if (pending == null) throw new AssertionError("No concurrent visit");
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return PlanningWave.observe(pending); }
                public Integer result() { pending.join(); return calls; }
            }, budget);
            if (job.get(10, TimeUnit.SECONDS) != 2 || budget.searchWork() != 9)
                throw new AssertionError("Lost continuation or duplicate work");
        }
    }

    // The last cursor waits for its turn. All earlier ones must have
    // simultaneous leases and debit one account, even on a short visit.
    private static void overlap(int width) throws Exception {
        var budget = new PlanningBudget(0, 7 * width, () -> false);
        var queue = new AnytimeQueue(budget);
        for (int i = 0; i <= width; i++) queue.add(i);
        var entered = new CountDownLatch(width);
        var results = new PlanChannel<String>(1);
        try (var scheduler = new PlanningScheduler(width, 1, 32, Long.MAX_VALUE)) {
            var job = scheduler.submit(new PlanningScheduler.Work<Integer>() {
                PlanningWave pending;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (pending != null) return true;
                    if (queue.parallel(slice, results, t -> (int) t.key() != 0, (ticket, signal) -> { throw new AssertionError(); }) != null)
                        throw new AssertionError("Leased a dependent cursor");
                    pending = queue.parallel(slice, results, t -> true, (ticket, signal) -> {
                        entered.countDown();
                        await(entered);
                        do {
                            budget.charge(1);
                        } while (budget.continueTurn());
                    });
                    if (pending == null) throw new AssertionError("Parallel visit refused");
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return PlanningWave.observe(pending); }

                public Integer result() {
                    pending.join();
                    var ticket = queue.select();
                    ticket.release();
                    return (int) ticket.key();
                }
            }, budget);
            if (job.get(10, TimeUnit.SECONDS) != width || budget.searchWork() != 7 * width)
                throw new AssertionError("Parallel fairness or accounting: " + budget.searchWork());
        }
    }

    // A dependent cursor in the middle cannot suppress its independent
    // siblings. Once a worker has a result, the owner takes it before
    // resuming ordinary service, even if that worker has used more work.
    private static void partialHandoff() throws Exception {
        var budget = new PlanningBudget(0, 32, () -> false);
        var queue = new AnytimeQueue(budget);
        var first = queue.add(0);
        var dependent = queue.add(1);
        var publisher = queue.add(2);
        var entered = new CountDownLatch(2);
        var results = new PlanChannel<String>(1);
        try (var scheduler = new PlanningScheduler(2, 1, 32, Long.MAX_VALUE)) {
            var job = scheduler.submit(new PlanningScheduler.Work<Boolean>() {
                PlanningWave pending;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (pending != null) {
                        pending.join();
                        var ticket = queue.select();
                        if (ticket != publisher) throw new AssertionError("Staged result lost priority");
                        try (var visit = ticket.begin()) {
                            budget.charge(1);
                        }
                        var next = queue.select();
                        if (next != dependent) throw new AssertionError("Owner-only cursor starved");
                        next.release();
                        return true;
                    }
                    pending = queue.parallel(slice, results, t -> t != dependent, (ticket, signal) -> {
                        entered.countDown();
                        await(entered);
                        if (ticket == publisher) {
                            budget.charge(5);
                            ticket.returnToOwner();
                            signal.requestOwner();
                        } else if (ticket == first) budget.charge(1);
                        else throw new AssertionError("Leased owner-only cursor");
                    });
                    if (pending == null) throw new AssertionError("Independent subset refused");
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return PlanningWave.observe(pending); }
                public Boolean result() { return true; }
            }, budget);
            if (!job.get(10, TimeUnit.SECONDS) || budget.searchWork() != 7)
                throw new AssertionError("Lost shared charge");
        }
    }

    private static void await(CountDownLatch event) {
        try {
            if (!event.await(5, TimeUnit.SECONDS)) throw new AssertionError("No concurrent handoff");
        } catch (InterruptedException stop) {
            throw new AssertionError(stop);
        }
    }

    // The first lease waits for the third. A second worker finishing its
    // own cursor must be able to pick that third cursor up in the same visit.
    private static void transfer(boolean evidence) throws Exception {
        var budget = new PlanningBudget(0, 16, () -> false);
        var results = new PlanChannel<String>(1);
        var queue = new AnytimeQueue(budget);
        for (int i = 0; i < 3; i++) queue.add(i);
        var started = new CountDownLatch(1);
        var handed = new CountDownLatch(1);
        var visits = new java.util.concurrent.atomic.AtomicIntegerArray(3);
        try (var scheduler = new PlanningScheduler(2, 1, 32, Long.MAX_VALUE)) {
            scheduler.submit(new PlanningScheduler.Work<Boolean>() {
                PlanningWave pending;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (pending != null) return true;
                    pending = queue.parallel(slice, results, t -> true, (ticket, exchange) -> {
                        int id = (int) ticket.key();
                        if (visits.incrementAndGet(id) != 1) throw new AssertionError("Duplicate cursor");
                        budget.charge(1);
                        if (id == 0) {
                            started.countDown();
                            await(handed);
                            if (!exchange.changed()) throw new AssertionError("Missed peer notification");
                        } else if (id == 1) {
                            await(started);
                        } else {
                            while (budget.continueTurn()) budget.charge(1);
                            if (evidence) results.proveOriginal();
                            else exchange.requestOwner();
                            handed.countDown();
                        }
                    });
                    if (pending == null) throw new AssertionError("Missing wave");
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return PlanningWave.observe(pending); }
                public Boolean result() { pending.join(); return true; }
            }, budget).get(10, TimeUnit.SECONDS);
            // One operation on the first lane. The second lane has eight
            // service units, including one unbilled transfer.
            if (budget.searchWork() != 8 || budget.managementMetrics().dispatchUnits() != 1 ||
                    evidence != results.latest().status().originalInfeasible())
                throw new AssertionError("Unexpected service " + budget.searchWork() + " " + budget.managementMetrics());
        }
    }

    private static String wake(boolean secondLease) {
        var budget = new PlanningBudget(0, 128, () -> false);
        var queue = new AnytimeQueue(budget);
        var first = queue.add("a");
        var ahead = queue.add("b", 1, 64L * SCALE);
        var waiting = queue.add("w");
        waiting.ready(false);
        if (queue.select() != first || secondLease && queue.select() != ahead)
            throw new AssertionError("Wrong initial leases");
        waiting.ready(true);
        queue.add("n");
        if (secondLease) ahead.release();
        first.release();
        var trace = new StringBuilder();
        for (int i = 0; i < 12; i++) {
            var next = queue.select();
            try (var turn = next.begin()) {
                budget.charge(1);
                trace.append(next.key());
            }
        }
        if (budget.searchWork() != trace.length()) throw new AssertionError("Lease charged search work");
        return trace.toString();
    }

    // An outstanding lease cannot give a future arrival credit for work
    // that the available siblings have actually completed in its absence.
    private static void wakeAfterService(boolean grouped, boolean arrival) {
        int warmup = 768, window = 192;
        var budget = new PlanningBudget(0, warmup + window, () -> false);
        var root = new AnytimeQueue(budget);
        var children = grouped ? new AnytimeQueue(budget) : root;
        var held = children.add("leased");
        var active = children.add("active");
        var waiting = arrival ? null : children.add("waiting");
        if (waiting != null) waiting.ready(false);
        var group = grouped ? root.add("group") : null;
        if (grouped) root.add("independent");
        if (children.select() != held) throw new AssertionError("Wrong first lease");
        int[] visits = new int[grouped ? 3 : 2];
        try {
            for (int i = 0; i < warmup + window; i++) {
                if (i == warmup) {
                    if (arrival) waiting = children.add("late");
                    else waiting.ready(true);
                }
                var selected = root.select();
                try (var owner = selected.begin()) {
                    var leaf = selected == group ? children.select() : selected;
                    try (var child = leaf == selected ? null : leaf.begin()) {
                        budget.charge(1);
                        if (i >= warmup) visits[leaf == active ? 0 : leaf == waiting ? 1 : 2]++;
                    }
                }
            }
        } finally {
            held.release();
        }
        if (budget.searchWork() != warmup + window) throw new AssertionError("Lost visit work");
        for (int n : visits) if (Math.abs(n - window / visits.length) > 1)
            throw new AssertionError("Idle credit grouped=" + grouped + " arrival=" + arrival +
                    " visits=" + java.util.Arrays.toString(visits));
    }

    // A new sibling can hold the local minimum until just after a visit.
    // If it leaves before doing work, the paid leaf still owes its service.
    private static void transientSibling(boolean park) {
        int visits = 512;
        var budget = new PlanningBudget(0, visits, () -> false);
        var root = new AnytimeQueue(budget);
        var children = new AnytimeQueue(budget);
        var family = root.add("group");
        root.add("peer");
        children.add("active");
        var temporary = park ? children.add("waiting") : null;
        if (park) temporary.ready(false);
        int peer = 0;
        for (int i = 0; i < visits; i++) {
            var selected = root.select();
            try (var owner = selected.begin()) {
                if (selected != family) {
                    peer++;
                    budget.charge(1);
                    continue;
                }
                try (var leaf = children.select().begin()) {
                    if (park) temporary.ready(true);
                    else temporary = children.add("new");
                    budget.charge(1);
                }
                if (park) temporary.ready(false);
                else temporary.finish();
            }
        }
        if (Math.abs(peer - visits / 2) > 1 || budget.searchWork() != visits)
            throw new AssertionError("Transient sibling erased work: park=" + park + " peer=" + peer);
    }

    // An earlier dispatch can complete inside another lease of the same
    // ticket or of a sibling. Only the immutable route owns that service.
    private static void delayedReceipt(int enclosing) {
        var budget = new PlanningBudget(0, 8192, () -> false);
        var queue = new AnytimeQueue(budget);
        queue.add(0);
        var other = queue.add(1);
        var last = queue.add(2);
        AnytimeQueue.Route route;
        try (var original = queue.select().begin()) {
            original.focus(64);
            route = original.route();
        }
        other.ready(enclosing != 0);
        last.ready(enclosing != 0);
        try (var later = enclosing < 0 ? null : queue.select().begin();
             var worker = route.enter(4096L * SCALE)) {
            budget.charge(4096);
        }
        other.ready(true);
        last.ready(true);
        int[] hits = new int[3];
        for (int i = 0; i < 320; i++) {
            var ticket = queue.select();
            try (var turn = ticket.begin()) {
                hits[(int) ticket.key()]++;
                budget.charge(1);
            }
        }
        // 4096/64 + 320 gives exactly 128 units per competitor.
        if (hits[0] != 64 || hits[1] != 128 || hits[2] != 128 || budget.searchWork() != 4416)
            throw new AssertionError("Receipt inside " + enclosing + " changed service " + java.util.Arrays.toString(hits));
    }

    private static void donated(int workers, boolean wrapped, boolean competing, long ticks, int setup) throws Exception {
        donated(workers, wrapped, competing, ticks, setup, 0);
    }

    private static void donated(int workers, boolean wrapped, boolean competing, long ticks, int setup, int views) throws Exception {
        int visit = 32;
        var budget = new PlanningBudget(0, 1024, () -> false);
        var queue = new AnytimeQueue(budget);
        queue.add("family", ticks, 0);
        if (competing) queue.add("peer");
        var wrapper = new AnytimeQueue(budget);
        wrapper.add("only");
        var encodings = AnytimeQueue.variants(budget);
        for (int i = 0; i < views; i++) encodings.add(i);
        try (var scheduler = new PlanningScheduler(workers, 2, visit, Long.MAX_VALUE)) {
            var job = scheduler.submit(new PlanningScheduler.Work<List<Integer>>() {
                CompletableFuture<List<Integer>> pending;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (pending != null) return pending.isDone();
                    try (var owner = queue.select().begin();
                         var shell = wrapped ? wrapper.select().begin() : null;
                         var view = views == 0 ? null : encodings.select().begin()) {
                        if (setup > 0) budget.charge(setup);
                        pending = slice.fork(PlanningBudget.Phase.SOLVE, Collections.nCopies(workers, () -> {
                            if (budget.yieldRequested()) throw new AssertionError("No first transition");
                            int paid = 0;
                            do {
                                budget.charge(1);
                                paid++;
                            } while (budget.continueTurn());
                            return paid;
                        }));
                    }
                    return false;
                }

                public CompletableFuture<?> waitingFor() { return pending; }
                public List<Integer> result() { return pending.join(); }
            }, budget);
            var paid = job.get(5, TimeUnit.SECONDS);
            int expected = competing ? (int) Math.max(1, ticks / SCALE - setup) : visit;
            if (!paid.equals(Collections.nCopies(workers, expected)) || budget.searchWork() != setup + workers * expected)
                throw new AssertionError("Worker service " + paid + ", expected " + expected + " per worker" +
                        ", wrapped=" + wrapped + ", views=" + views + ", search work=" + budget.searchWork());
        }
    }
}
