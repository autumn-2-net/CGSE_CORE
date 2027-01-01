// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** A funded tableau must still yield if a longer-lived basis snapshot does not fit. */
public final class CountNumericWorkspaceTest {
    private static final int N = 32;
    private static final long TABLE = CountNumericRelaxation.workspaceBytes(N, N);

    private static PlanningBudget budget(long memory) {
        return new PlanningBudget(0, 100_000, memory, () -> false, System::nanoTime);
    }

    private static List<ExactLinearProgram.Constraint> box() {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < N; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), TEN));
        return rows;
    }

    private static BigInteger[] filled(BigInteger value) {
        var values = new BigInteger[N];
        Arrays.fill(values, value);
        return values;
    }

    public static void main(String[] args) {
        uninterruptedAndSliced();
        preserveParkedFrontier();
        replacement();
        cancellation();
        projected();
    }

    private static void preserveParkedFrontier() {
        long retained = CountNumericRelaxation.retainedBytes(N, N, N);
        // A sibling owns all bytes beyond what the simplex itself requires.
        // Exercise both an empty session and a second, incompatible basis.
        for (boolean previous : new boolean[]{false, true}) {
            long parked = retained - TABLE;
            var b = budget(previous ? retained + parked : retained);
            var rows = box();
            var cost = filled(ONE);
            try (var session = new CountNumericRelaxation.Session()) {
                if (previous) {
                    if (session.solve(N, rows, cost, b) == null || b.reservedBytes() != retained)
                        throw new AssertionError("unfunded first basis");
                    rows.set(0, new ExactLinearProgram.Constraint(Map.of(0, TWO), TEN));
                }
                b.reserve(parked);
                var prior = b.parked(shortage -> {
                    throw new AssertionError("optional snapshot requested " + shortage + " parked bytes");
                });
                try {
                    var result = session.solve(N, rows, cost, b);
                    if (result == null || result.point()[0] != (previous ? 5 : 10) ||
                            b.reservedBytes() != parked + (previous ? retained : 0))
                        throw new AssertionError("failed to fit the required tableau");
                } finally {
                    b.parked(prior);
                    b.release(parked);
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("leaked reservation");
        }
    }

    private static void uninterruptedAndSliced() {
        var whole = budget(TABLE);
        var rows = box();
        var cost = filled(ONE);
        var reference = CountNumericRelaxation.solve(N, rows, cost, whole);
        if (reference == null || reference.pivots() != N) throw new AssertionError("bad box");
        var b = budget(TABLE);
        try (var session = new CountNumericRelaxation.Session()) {
            CountNumericRelaxation.Result answer;
            int visits = 0;
            do {
                long before = b.searchWork();
                answer = LpTurns.visit(b, () -> session.solve(N, rows, cost, b));
                if (++visits > N + 2 || b.searchWork() - before >= whole.searchWork())
                    throw new AssertionError("local visit ignored the turn");
                if (answer == null && (!session.pending() || b.reservedBytes() != TABLE))
                    throw new AssertionError("unfinished tableau lost its workspace");
            } while (answer == null);
            if (session.pending() || session.rebuilt() != 1 || session.resumed() == 0 ||
                    answer.pivots() != reference.pivots() || !Arrays.equals(answer.point(), reference.point()) ||
                    !Arrays.equals(answer.dual(), reference.dual()) || b.searchWork() != whole.searchWork())
                throw new AssertionError("changed simplex trajectory");
            if (b.reservedBytes() != 0) throw new AssertionError("retained an unfunded basis");
            if (session.solve(N, rows, cost, b) == null || session.reused() != 0 || session.rebuilt() != 2)
                throw new AssertionError("completed cold tableau escaped");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("second solve leaked");
    }

    private static void replacement() {
        for (int change = 0; change < 3; change++) {
            var b = budget(TABLE);
            var rows = box();
            var cost = filled(ONE);
            try (var session = new CountNumericRelaxation.Session()) {
                if (LpTurns.visit(b, () -> session.solve(N, rows, cost, b)) != null || !session.pending())
                    throw new AssertionError("missing continuation");
                if (change == 0) rows.set(0, new ExactLinearProgram.Constraint(Map.of(0, ONE), TWO));
                if (change == 1) rows.set(0, new ExactLinearProgram.Constraint(Map.of(0, TWO), TEN));
                if (change == 2) cost[0] = ONE.negate();
                var answer = session.solve(N, rows, cost, b);
                double optimum = change == 0 ? 2 : change == 1 ? 5 : 0;
                if (answer == null || answer.point()[0] != optimum || session.invalidated() != 1 ||
                        session.rebuilt() != 2 || b.reservedBytes() != 0)
                    throw new AssertionError("changed problem inherited a partial basis");
            }
        }
    }

    private static void cancellation() {
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, TABLE, stop::get, System::nanoTime);
        var rows = box();
        var cost = filled(ONE);
        try (var session = new CountNumericRelaxation.Session()) {
            LpTurns.visit(b, () -> session.solve(N, rows, cost, b));
            if (!session.pending()) throw new AssertionError("missing continuation");
            stop.set(true);
            try {
                session.solve(N, rows, cost, b);
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {
                if (session.pending() || b.reservedBytes() != 0) throw new AssertionError("cancelled basis retained");
            }
        }
    }

    private static void projected() {
        var demand = new LinkedHashMap<Integer, BigInteger>();
        var cost = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < N; i++) {
            demand.put(i, ONE.negate());
            cost.put(i, ONE);
        }
        var rows = List.of(new ExactLinearProgram.Constraint(demand, TWO.negate()),
                new ExactLinearProgram.Constraint(cost, TEN.multiply(valueOf(N))));
        var low = filled(ZERO);
        var high = filled(TEN);
        long projection = CountLpProjection.bytes(rows, N, null, budget(TABLE));
        long total = projection + CountNumericRelaxation.workspaceBytes(N, N + 1);
        var b = budget(total);
        try (var owner = new CountLpLearning.Session(true)) {
            try (var first = LpTurns.visit(b, () -> owner.solve(rows, low, high, b))) {
                if (first != null || !owner.pending() || b.reservedBytes() == 0)
                    throw new AssertionError("unfunded projection input");
            }
            // Sizing and materialization can now yield before the solver
            // leases its tableau. Both reservations must overlap at handoff.
            while (b.reservedBytes() != total) {
                long held = b.reservedBytes();
                long before = b.serviceTicks();
                try (var partial = LpTurns.visit(b, owner::resume)) {
                    if (partial != null || !owner.pending() || b.reservedBytes() < held ||
                            b.reservedBytes() > total || before == b.serviceTicks())
                        throw new AssertionError("released the active projection " + b.reservedBytes() + "/" + total);
                }
            }
            try (var result = owner.resume()) {
                if (result == null || result.integerPoint == null || owner.pending() ||
                        !TWO.equals(Arrays.stream(result.integerPoint).reduce(ZERO, BigInteger::add)))
                    throw new AssertionError("lost the phase I solution");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("projection leaked");
    }
}
