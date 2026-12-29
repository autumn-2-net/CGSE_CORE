// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;
import static org.cgse.core.ExactLinearProgram.Result.*;

/** Exact replay, PLU reconstruction and certificate replay survive worker changes. */
public final class ExactProbeSliceTest {
    private record Model(List<Constraint> rows, BigInteger[] cost, BigInteger target) {}

    // Each block is I + 11'. Its sum of rows is the objective. The proposed
    // target attains every row, and invertibility makes the optimum unique.
    // A negative RHS instead contradicts x >= 0 and the nonnegative row.
    private static Model model(BigInteger target) {
        int n = 48, width = 8;
        var rows = new ArrayList<Constraint>();
        var c = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            var a = new TreeMap<Integer, BigInteger>();
            int first = i / width * width;
            for (int j = first; j < first + width; j++) a.put(j, j == i ? TWO : ONE);
            c[i] = target == null ? ZERO : valueOf(width + 1);
            rows.add(new Constraint(a, target == null ? valueOf(i == 0 ? -1 : 1) : target.multiply(c[i])));
        }
        return new Model(List.copyOf(rows), c, target);
    }

    private static long solve(Model m, ExecutorService other) throws Exception {
        var b = new PlanningBudget(0, 500_000, () -> false);
        try (var p = ExactLinearProgram.probe(m.rows, m.cost, b, null)) {
            require(p != null, "probe declined");
            for (int i = 0; ; i++) {
                require(i <= 500_000, "no progress");
                boolean done = other == null ? p.step() : i % 73 == 1
                        ? other.submit(() -> LpTurns.visit(b, p::step)).get() : LpTurns.visit(b, p::step);
                if (done) break;
                require(p.result() == null, "partial evidence");
            }
            if (m.target == null) {
                require(p.result() == INFEASIBLE, "missing contradiction");
                var evidence = CountProof.certificate("probe", m.cost.length, m.rows, List.of(), p.certificate(), true);
                require(CountProof.verify(evidence, 100_000) == CountProof.Verdict.VERIFIED, "wrong ray");
            } else {
                require(p.result() == OPTIMAL, "lost optimum");
                for (var x : p.point()) require(x.equals(ExactRational.of(m.target)), "wrong optimum");
            }
            return b.searchWork();
        } finally {
            require(b.reservedBytes() == 0, "retained probe");
        }
    }

    private static void cancel(Model m) {
        int[] basis = new int[m.cost.length];
        Arrays.setAll(basis, j -> j);
        var stop = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, stop::get);
        try (var test = ExactBasisCheck.checking(basis.length, m.rows, m.cost, basis, -1, b)) {
            require(test != null, "basis declined");
            for (int i = 0; i < 1_000; i++) {
                long before = b.searchWork();
                require(LpTurns.visit(b, test::advance) == null && b.searchWork() == before + 1, "lost cursor");
            }
            require(b.reservedBytes() > 0, "missing owner");
            stop.set(true);
            try {
                LpTurns.visit(b, test::advance);
                throw new AssertionError("lost cancellation");
            } catch (CancellationException expected) {
                require(b.reservedBytes() == 0, "cancelled basis still owns storage");
            }
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    public static void main(String[] args) throws Exception {
        var other = Executors.newSingleThreadExecutor();
        try {
            // A double hint of 2^54 requires exact basis reconstruction.
            var large = model(ONE.shiftLeft(54));
            for (var m : List.of(large, model(ONE), model(null))) {
                long work = solve(m, null);
                require(solve(m, other) == work, "visit-dependent work");
            }
            cancel(large);
        } finally {
            other.shutdownNow();
        }
        System.out.println("Exact LP visit boundaries, transfer and cancellation passed");
    }
}
