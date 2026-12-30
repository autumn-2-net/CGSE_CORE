// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from RepairSafetyProbe-f29da755e408. The original is archived in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

public final class RepairSafetyProbe {
    private static int witnesses, oracleSat, cancelled, exhausted;

    private static BigInteger b(long v) { return BigInteger.valueOf(v); }

    private static boolean oracle(RepairSchedulingProbe.Model m) {
        BigInteger[] v = m.lo().clone();
        while (true) {
            if (m.valid(v)) return true;
            int i = 0;
            while (i < v.length && v[i].equals(m.hi()[i])) {
                v[i] = m.lo()[i];
                i++;
            }
            if (i == v.length) return false;
            v[i] = v[i].add(b(1));
        }
    }

    private static void sample(Random r, int id) {
        int n = 2 + r.nextInt(4);
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        var p = new ExactRational[n];
        for (int i = 0; i < n; i++) {
            lo[i] = b(r.nextInt(5) - 2);
            hi[i] = lo[i].add(b(2 + r.nextInt(3)));
            p[i] = ExactRational.of(lo[i]).add(new ExactRational(b(1 + r.nextInt(3)), b(2)));
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 0; j < 3 + r.nextInt(9); j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var sum = ExactRational.ZERO;
            for (int i = 0; i < n; i++) {
                var c = b(r.nextInt(9) - 4);
                if (c.signum() != 0) {
                    terms.put(i, c);
                    sum = sum.add(p[i].multiply(ExactRational.of(c)));
                }
            }
            rows.add(new ExactLinearProgram.Constraint(terms, sum.ceil().subtract(b(r.nextInt(2)))));
        }
        var model = new RepairSchedulingProbe.Model(rows, lo, hi, p);
        boolean sat = oracle(model);
        if (sat) oracleSat++;
        var budget = new PlanningBudget(0, 4_000_000, 32L << 20, () -> false, System::nanoTime);
        try (var candidate = model.repair(budget)) {
            var owner = new AnytimeQueue.Route(new AnytimeQueue(budget).add(model), null);
            boolean done = false;
            if (id % 2 == 0) {
                while (!done) {
                    try (var turn = owner.enter(64 * PlanningBudget.WORK_SCALE)) {
                        do { done = candidate.step(); } while (!done && !turn.yielded());
                    }
                }
            } else while (!candidate.step()) {}
            var answer = candidate.counts();
            if (answer != null) {
                witnesses++;
                if (!sat || !model.valid(answer)) throw new AssertionError("False SAT " + id);
                var old = answer[0];
                answer[0] = b(999);
                if (!candidate.counts()[0].equals(old)) throw new AssertionError("Mutable result");
            }
            for (int j = 0; j < 3; j++) if (!candidate.step()) throw new AssertionError("Reopened terminal");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Oracle leak");
    }

    private static void lifecycle(int stop, long bytes, long remaining) {
        var m = RepairSchedulingProbe.coloring(4, 1);
        var polls = new AtomicInteger();
        var budget = new PlanningBudget(0, 4_000_000, bytes,
                () -> stop > 0 && polls.incrementAndGet() > stop, System::nanoTime);
        try (var repair = m.repair(budget)) {
            if (remaining >= 0) budget.charge(Math.max(0, budget.remainingWork() - remaining));
            while (!repair.step()) {}
            if (repair.counts() != null) m.checkColoring(repair.counts());
            repair.close();
        } catch (CancellationException expected) {
            if (stop <= 0 || polls.get() <= stop) throw expected;
            cancelled++;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT &&
                    limit.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw limit;
            exhausted++;
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Lifecycle leak " + stop + "/" + bytes);
    }

    private static void fairness() {
        // Keep a competing worker runnable until the original clique is
        // solved. Its LP relaxation pins x to zero. Repeatedly restarting
        // the restricted box cannot reach the mandatory x=2 witness.
        var model = RepairSchedulingProbe.coloring(6, 0);
        var b = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
        var queue = new AnytimeQueue(b);
        var owner = queue.add(model);
        queue.add("peer");
        int handoffs = 0;
        long spent = 0;
        boolean resumed = false, done = false;
        try (var search = model.repair(b)) {
            while (!done) {
                var ticket = queue.select();
                try (var turn = ticket.begin()) {
                    long before = b.threadTicks();
                    if (ticket == owner) {
                        done = search.step();
                        resumed |= handoffs > 0 && b.threadTicks() > before;
                    } else {
                        b.charge(64);
                        handoffs++;
                    }
                    spent += b.threadTicks() - before;
                }
            }
            if (!resumed || handoffs < 2 || spent != b.threadTicks())
                throw new AssertionError("Starved or unaccounted worker");
            if (search.counts() == null) throw new AssertionError("Lost the wide-domain repair");
            model.checkColoring(search.counts());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Fairness leak");
        System.out.println("Peer handoffs=" + handoffs + " combined work=" + b.nodes());
    }

    public static void main(String[] args) {
        Random r = new Random(20261003);
        for (int i = 0; i < 400; i++) sample(r, i);
        for (int stop = 1; stop < 120; stop++) lifecycle(stop, 64L << 20, -1);
        for (int stop = 500; stop <= 24000; stop += 500) lifecycle(stop, 64L << 20, -1);
        for (long quota : new long[]{0, 1, 7, 100, 1000, 4096, 10000, 25000}) lifecycle(0, 64L << 20, quota);
        for (long bytes : new long[]{1, 4096, 8192, 12288, 16384, 32768, 65536, 131072, 1048576})
            lifecycle(0, bytes, -1);
        fairness();
        if (cancelled == 0 || exhausted == 0 || witnesses == 0) throw new AssertionError("Missing coverage");
        System.out.println("400 exhaustive models, SAT=" + oracleSat + " witnessed=" + witnesses
                + " cancelled=" + cancelled + " exhausted=" + exhausted);
    }
}
