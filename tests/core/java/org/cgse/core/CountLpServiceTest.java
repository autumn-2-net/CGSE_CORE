// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Paused Boolean LPs share the parent's paid service and retain only their own domain. */
public final class CountLpServiceTest {
    private static final int N = 64;

    public static void main(String[] args) throws Exception {
        var rows = model();
        var workers = new ExecutorService[] {Executors.newSingleThreadExecutor(), Executors.newSingleThreadExecutor()};
        try {
            var local = visit(rows, workers, false);
            var moved = visit(rows, workers, true);
            if (!local.equals(moved)) throw new AssertionError("Worker migration changed LP service");
            interrupted(rows);
        } finally {
            for (var worker : workers) worker.shutdownNow();
        }
    }

    private record Receipt(long ticks, long slices, long cuts, List<Double> point) {}

    private static Receipt visit(List<Constraint> rows, ExecutorService[] workers, boolean migrate) throws Exception {
        var budget = budget(new AtomicBoolean());
        try (var owner = new CountLcg(rows, bounds(ZERO), bounds(ONE), budget).learnedRelaxation()) {
            long calls = 0;
            boolean partial = false;
            while (owner.relaxationPoint() == null && calls < 100_000) {
                int worker = migrate ? (int) (calls & 1) : 0;
                var done = workers[worker].submit(() -> LpTurns.visit(budget, owner::step)).get(30, TimeUnit.SECONDS);
                calls++;
                partial |= owner.pendingRelaxation();
                if (done && owner.relaxationPoint() == null) throw new AssertionError("Lost LP proposal");
            }
            if (!partial || owner.relaxationPoint() == null || owner.pendingRelaxation()) throw new AssertionError("LP failed to resume");
            return new Receipt(budget.searchTicks(), calls, owner.cutProgress(),
                    Arrays.stream(owner.relaxationPoint()).boxed().toList());
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Retained solver memory");
        }
    }

    private static void interrupted(List<Constraint> rows) {
        for (boolean cancel : new boolean[]{false, true}) {
            var stop = new AtomicBoolean();
            var budget = budget(stop);
            var low = bounds(ZERO);
            var high = bounds(ONE);
            try (var lp = new CountLpLearning.Session(false)) {
                try (var first = LpTurns.visit(budget, () -> lp.solve(rows, low, high, budget))) {
                    if (first != null || !lp.pending()) throw new AssertionError("Missing partial LP");
                }
                stop.set(cancel);
                low[0] = high[0];
                try (var next = lp.solve(rows, low, high, budget)) {
                    if (cancel || next == null || lp.pending() || next.point == null || next.point[0] != 1)
                        throw new AssertionError("Continued the previous RHS");
                } catch (CancellationException expected) {
                    if (!cancel) throw expected;
                }
            } finally {
                if (budget.reservedBytes() != 0) throw new AssertionError("Pending projection leaked");
            }
        }
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 4_000_000, 32L << 20, stop::get, System::nanoTime);
    }

    private static BigInteger[] bounds(BigInteger value) {
        var a = new BigInteger[N];
        Arrays.fill(a, value);
        return a;
    }

    private static List<Constraint> model() {
        var rows = new ArrayList<Constraint>();
        var random = new Random(20261228L);
        for (int r = 0; r < 32; r++) {
            var a = new LinkedHashMap<Integer, BigInteger>();
            while (a.size() < 13) a.put(random.nextInt(N), valueOf(random.nextInt(20) + 1));
            var bound = ZERO;
            for (var term : a.entrySet()) if (term.getKey() % 2 == 0) bound = bound.add(term.getValue());
            rows.add(new Constraint(a, bound));
            a.replaceAll((k, v) -> v.negate());
            rows.add(new Constraint(a, bound.negate()));
        }
        return rows;
    }
}
