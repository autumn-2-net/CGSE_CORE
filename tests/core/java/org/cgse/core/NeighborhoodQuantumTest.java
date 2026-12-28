// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A unique shipment, handoffs below the cold setup threshold and a one-shot workspace. */
public final class NeighborhoodQuantumTest {
    private static final int N = 64;
    private static final long ROOM = 128L << 20;

    public static void main(String[] args) {
        var view = model();
        long work = visits(view);
        deliver(view, 60_000_000, ROOM);
        // The LP can finish but copying its point cannot fit in this numerical balance.
        deliver(view, N + 16 * (work - N / 2), ROOM);
        // The smaller scratch tableau fits. Retaining its rows across calls does not.
        deliver(view, 60_000_000, 3L << 20);
        cancel(view);
        System.out.println("Retained numerical visits, completed point, low memory and cancellation passed");
    }

    private static long visits(CountModelViews.View view) {
        var b = budget(60_000_000, ROOM, new AtomicBoolean());
        long measured;
        try (var session = new CountLpHint.Session()) {
            var attempt = new CountLpHint.Attempt();
            try (var first = session.start(view.rows(), view.lower(), view.upper(), b, 262144, 4096, attempt)) {
                check(first == null && session.pending(), "Expected a retained tableau");
            }
            boolean lifted = false, ready = false;
            for (int visit = 0; visit < 256 && !lifted; visit++) {
                long need = session.minimumVisit(), before = b.threadTicks();
                check(need > 0 && need < 1024, "Paid setup required twice");
                try (var refused = session.resume(need - 1, attempt)) {
                    check(refused == null && session.pending() && b.threadTicks() == before &&
                            attempt.outcome == CountLpHint.Outcome.WORK_LIMIT, "Charged an unusable tail");
                }
                ready |= session.ready();
                try (var point = session.resume(need, attempt)) {
                    check(b.threadTicks() > before, "A funded step stalled");
                    if (point != null) {
                        for (int i = 0; i < N; i++)
                            check(Math.round(point.point[i]) == value(i), "Lost a frozen coordinate");
                        lifted = true;
                    } else check(session.pending(), "Lost the tableau");
                }
            }
            check(lifted && ready && session.resumptions() > 1, "No retained numerical handoff");
            measured = b.nodes();
        }
        check(b.reservedBytes() == 0, "Hint leaked");
        return measured;
    }

    private static void deliver(CountModelViews.View view, long total, long memory) {
        var b = budget(total, memory, new AtomicBoolean());
        try (var s = open(view, b)) {
            long before = b.threadTicks(), peak = 0;
            int steps = 0;
            for (;;) {
                long start = s.work();
                boolean done = s.step();
                peak = Math.max(peak, s.work() - start);
                check(++steps < 100, "Did not finish a bounded neighborhood");
                if (!done) continue;
                if (!s.paused()) break;
                s.resume(4096);
            }
            check(s.work() == b.workSince(before), "Local charge differs from actual work");
            check(s.counts() != null && s.counts().length == N, "Lost a shipment");
            for (int i = 0; i < N; i++)
                check(s.counts()[i].equals(BigInteger.valueOf(value(i))), "Incorrect shipment");
            if (memory == ROOM) check(steps > 1 && peak < 65536, "One large numerical step");
        }
        check(b.reservedBytes() == 0, "Delivery leaked");
    }

    private static void cancel(CountModelViews.View view) {
        var cancelled = new AtomicBoolean();
        var b = budget(60_000_000, ROOM, cancelled);
        try (var s = open(view, b)) {
            check(!s.step(), "Cancellation fixture completed early");
            cancelled.set(true);
            try { s.step(); throw new AssertionError("Ignored cancellation"); }
            catch (CancellationException expected) {}
        }
        check(b.reservedBytes() == 0, "Cancellation leaked");
    }

    private static PlanningBudget budget(long total, long bytes, AtomicBoolean cancelled) {
        return new PlanningBudget(0, total, bytes, cancelled::get, System::nanoTime);
    }

    private static CountRelaxationNeighborhood open(CountModelViews.View view, PlanningBudget b) {
        var domains = new CountModelViews.Domains(view.lower(), view.upper(), 0);
        var s = CountRelaxationNeighborhood.create(view, domains, b, 4096);
        check(s != null, "Neighborhood declined");
        s.resume(4096); // The portfolio selects the arm before the first step.
        return s;
    }

    private static long value(int i) { return 100003 + 193L * i; }

    private static CountModelViews.View model() {
        var low = new BigInteger[N]; var high = new BigInteger[N];
        Arrays.fill(low, BigInteger.ZERO); Arrays.fill(high, BigInteger.valueOf(1000003));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // The diagonal exceeds the sum of the remaining entries in each row,
        // so the planted exact solution is unique.
        for (int i = 0; i < N; i++) {
            var plus = new TreeMap<Integer, BigInteger>(); var minus = new TreeMap<Integer, BigInteger>();
            long rhs = 0;
            for (int j = 0; j < N; j++) {
                long a = (i == j ? 3200 : 0) + 1 + (7 * i + 13 * j + 11) % 40;
                plus.put(j, BigInteger.valueOf(a)); minus.put(j, BigInteger.valueOf(-a));
                rhs += a * value(j);
            }
            rows.add(new ExactLinearProgram.Constraint(plus, BigInteger.valueOf(rhs)));
            rows.add(new ExactLinearProgram.Constraint(minus, BigInteger.valueOf(-rhs)));
        }
        return new CountModelViews.View("ship", rows, low, high, new CountModelViews.Shape(N, 2L * N * N, 12, N),
                null, CountModelViews.Semantics.EQUIVALENT, null);
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
