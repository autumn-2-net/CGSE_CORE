// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import static java.math.BigInteger.*;

/** Declining a turn does not execute a check or manufacture a zero child grant. */
public final class ContinuationAdmissionTest {
    private static void refused(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Exhausted continuation admitted");
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw limit;
        }
    }

    private static CountStructureSearch parked(PlanningBudget b) {
        // Free y keeps the frontier open after enforcing x=0. The repeated
        // restrictions put the first propagation over the 1024-unit turn.
        var rows = Collections.nCopies(300, new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO));
        var s = new CountStructureSearch(rows, new BigInteger[]{ZERO, ZERO}, new BigInteger[]{ONE, ONE}, b, 1024).retained();
        try {
            while (!s.step()) {}
            if (!s.paused() || s.counts() != null || s.infeasible()) throw new AssertionError("Expected open frontier");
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
                boolean resumed;
                public boolean advance(PlanningScheduler.Slice slice) {
                    try (var visit = meter.enter(b)) {
                        if (!resumed) {
                            search.resume(4096);
                            resumed = true;
                        }
                        return search.step();
                    }
                }
                public Boolean result() {
                    var point = search.counts();
                    if (point == null || !ZERO.equals(point[0]) || !Set.of(ZERO, ONE).contains(point[1]) ||
                            search.paused() || search.infeasible()) throw new AssertionError("Invalid point");
                    return true;
                }
                public Boolean limited(PlanningBudget.Exhausted stop) {
                    if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || resumed || !search.paused() ||
                            search.counts() != null || search.infeasible()) throw new AssertionError("Wrong handoff", stop);
                    return false;
                }
            };
            if (scheduler.submit(work, b).get(5, TimeUnit.SECONDS) == empty ||
                    meter.search() != PlanningBudget.units(b.searchTicks() - ticks) ||
                    (meter.search() == 0) != empty)
                throw new AssertionError("No-work refusal or worker debit mismatch");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Structural workspace retained");
    }

    public static void main(String[] args) throws Exception {
        turns(true);
        turns(false);
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 1, 16L << 20, stop::get, System::nanoTime);
        b.operation(PlanningBudget.Operation.SCAN, 0);
        if (b.remainingWork() != 0) throw new AssertionError("Only a partial unit remains");
        refused(() -> CountContinuation.deadline(0, 1, b));
        if (b.searchTicks() != 4) throw new AssertionError("A rejected grant spent the partial remainder");
        b.operations(PlanningBudget.Operation.SCAN, 0, 3);
        stop.set(true);
        try {
            CountContinuation.deadline(0, 1, b);
            throw new AssertionError("Cancellation lost");
        } catch (CancellationException expected) {}
        stop.set(false);
        if (b.searchWork() != 1) throw new AssertionError("Empty admission billed");
        // Explicit attempted checkpoints keep their established diagnostic cost.
        refused(b::check);
        refused(b::check);
        if (b.searchWork() != 3) throw new AssertionError("Attempt costs changed");
    }
}
