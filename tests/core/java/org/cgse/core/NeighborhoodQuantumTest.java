// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A unique shipment and measured handoffs during numerical setup and point delivery. */
public final class NeighborhoodQuantumTest {
    private static final int N = 64;
    private static final long ROOM = 128L << 20;

    public static void main(String[] args) {
        var view = model();
        int transfers = visits(view);
        long paid = deliver(view, transfers, 60_000_000, ROOM);
        check(deliver(view, transfers, paid, ROOM) == paid, "Resuming repeated or skipped charged work");
        deliver(view, transfers, 60_000_000, 3L << 20);
        cancel(view);
        System.out.println("Retained numerical visits, completed point, low memory and cancellation passed");
    }

    private static int visits(CountModelViews.View view) {
        var b = budget(60_000_000, ROOM, new AtomicBoolean());
        // Size each row, map variables, shift coefficients, add endpoints,
        // construct the objective and restore the original coordinates.
        long limit = view.rows().size() + view.shape().terms() + 4L * N;
        int transfers = 1;
        try (var session = new CountLpHint.Session()) {
            // The LP projection is sliced at worker boundaries, independent
            // of how many algorithms currently compete for a queue turn.
            try (var worker = new WorkerVisit(1, Long.MAX_VALUE).begin(b);
                 var first = LpTurns.visit(b, () -> session.start(view.rows(), view.lower(), view.upper(), b))) {
                check(first == null && session.transferring() && b.threadTicks() <= 2L * PlanningBudget.WORK_SCALE,
                        "Unbounded initial projection");
            }
            boolean lifted = false;
            int visits = 0;
            while (visits < 512 && !lifted) {
                long before = b.threadTicks();
                boolean transfer = session.transferring();
                try (var worker = transfer ? new WorkerVisit(1, Long.MAX_VALUE).begin(b) : null;
                     var point = LpTurns.visit(b, session::resume)) {
                    check(b.threadTicks() > before, "A funded step stalled");
                    if (transfer) {
                        check(++transfers <= limit, "Repeated projection or lifting");
                        check(b.threadTicks() - before <= 2L * PlanningBudget.WORK_SCALE, "Unbounded projection or lifting");
                    } else visits++;
                    if (point != null) {
                        for (int i = 0; i < N; i++)
                            check(Math.round(point.point[i]) == value(i), "Lost a frozen coordinate");
                        lifted = true;
                    } else check(session.pending(), "Lost the tableau");
                }
            }
            check(lifted && visits > 1, "No retained numerical handoff");
        }
        check(b.reservedBytes() == 0, "Hint leaked");
        return transfers;
    }

    private static long deliver(CountModelViews.View view, int transfers, long total, long memory) {
        var b = budget(total, memory, new AtomicBoolean());
        try (var s = open(view, b)) {
            long before = b.threadTicks(), peak = 0;
            int steps = 0;
            for (;;) {
                long start = s.work();
                boolean done = LpTurns.visit(b, s::step);
                peak = Math.max(peak, s.work() - start);
                check(++steps - transfers < 1024, "Did not finish a bounded neighborhood");
                if (done) break;
            }
            check(s.work() == b.workSince(before), "Local charge differs from actual work");
            check(s.counts() != null && s.counts().length == N, "Lost a shipment");
            for (int i = 0; i < N; i++)
                check(s.counts()[i].equals(BigInteger.valueOf(value(i))), "Incorrect shipment");
            if (memory == ROOM) check(steps > 1 && peak < 65536, "One large numerical step");
        }
        check(b.reservedBytes() == 0, "Delivery leaked");
        return b.searchWork();
    }

    private static void cancel(CountModelViews.View view) {
        var cancelled = new AtomicBoolean();
        var b = budget(60_000_000, ROOM, cancelled);
        try (var s = open(view, b)) {
            check(!LpTurns.visit(b, s::step), "Cancellation fixture completed early");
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
        var s = CountRelaxationNeighborhood.create(view, domains, b);
        check(s != null, "Neighborhood declined");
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
