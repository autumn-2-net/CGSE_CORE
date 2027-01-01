// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static java.math.BigInteger.*;

/** Move an unfinished search to a worker without resetting or double billing its request. */
public final class ContinuationAdmissionTest {
    private static void refused(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Exhausted continuation admitted");
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw limit;
        }
    }

    private static CountStructureSearch parked(PlanningBudget b) {
        // Free y keeps the frontier open after enforcing x=0.
        var rows = Collections.nCopies(300, new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO));
        var s = CountStructureSearch.cardinality(rows, new BigInteger[]{ZERO, ZERO}, new BigInteger[]{ONE, ONE}, b);
        try {
            if (s.step() || s.counts() != null || s.infeasible()) throw new AssertionError("Expected open frontier");
            return s;
        } catch (RuntimeException | Error failure) {
            s.close();
            throw failure;
        }
    }

    private static void turns(boolean empty) throws Exception {
        var b = new PlanningBudget(0, 8192, 16L << 20, () -> false, System::nanoTime);
        try (var search = parked(b); var scheduler = new PlanningScheduler(1, 1, 16, 1_000_000)) {
            if (empty) b.charge(b.remainingWork());
            long ticks = b.searchTicks();
            var meter = new PlanningBudget.Meter();
            var work = new PlanningScheduler.Work<Boolean>() {
                public boolean advance(PlanningScheduler.Slice slice) {
                    try (var visit = meter.enter(b)) {
                        return search.step();
                    }
                }
                public Boolean result() {
                    var point = search.counts();
                    if (point == null || !ZERO.equals(point[0]) || !Set.of(ZERO, ONE).contains(point[1]) ||
                            search.infeasible()) throw new AssertionError("Invalid point");
                    return true;
                }
                public Boolean limited(PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningStatus.Stop.SEARCH_LIMIT ||
                            search.counts() != null || search.infeasible()) throw new AssertionError("Wrong handoff", stop);
                    return false;
                }
            };
            if (scheduler.submit(work, b).get(5, TimeUnit.SECONDS) == empty ||
                    meter.search() != PlanningBudget.units(b.searchTicks() - ticks) ||
                    (empty ? meter.search() != 1 : meter.search() <= 0))
                throw new AssertionError("Attempted operation or worker debit mismatch");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Structural workspace retained");
    }

    static BigInteger[] solve(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                              PlanningBudget budget, long slice) {
        var queue = new AnytimeQueue(budget);
        queue.add(rows, slice * PlanningBudget.WORK_SCALE, 0);
        var repair = CountStructureSearch.choices(rows, low, high, budget).repair();
        if (repair == null) return null;
        try (var search = CountStructureSearch.repair(repair, rows, low, high, budget)) {
            while (true) {
                try (var turn = queue.select().begin()) {
                    do {
                        if (search.step()) {
                            if (search.infeasible()) throw new AssertionError("Repair proved an unsupported conflict");
                            return search.counts();
                        }
                        if (search.counts() != null || search.infeasible())
                            throw new AssertionError("Candidate on pause");
                    } while (!turn.yielded());
                }
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked repair workspace");
        }
    }

    public static void main(String[] args) throws Exception {
        turns(true);
        turns(false);
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 1, 16L << 20, stop::get, System::nanoTime);
        b.operation(PlanningBudget.Operation.SCAN, 0);
        if (b.remainingWork() != 0) throw new AssertionError("Only a partial unit remains");
        b.checkpoint();
        if (b.searchTicks() != 4) throw new AssertionError("A checkpoint spent the partial remainder");
        b.operations(PlanningBudget.Operation.SCAN, 0, 3);
        stop.set(true);
        try {
            b.checkpoint();
            throw new AssertionError("Cancellation lost");
        } catch (CancellationException expected) {}
        stop.set(false);
        if (b.searchWork() != 1) throw new AssertionError("Empty admission billed");
        // Explicit attempted checkpoints keep their established diagnostic cost.
        refused(() -> b.charge(1));
        refused(() -> b.charge(1));
        if (b.searchWork() != 3) throw new AssertionError("Attempt costs changed");
    }
}
