// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** The frozen matrix stays funded by its original lease during sparse LP replay. */
public final class CountWarmAdmissionTest {
    private static final int N = 128;

    public static void main(String[] args) {
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, 2_000_000, 2L << 20, cancelled::get, System::nanoTime);
        var input = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < N; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < 8; j++) terms.put((i + j) % N, ONE);
            input.add(new ExactLinearProgram.Constraint(terms, ONE));
        }
        var rows = List.copyOf(input);
        var cost = new BigInteger[N];
        Arrays.fill(cost, ZERO);
        try (var saved = freeze(rows, cost, budget)) {
            var changed = new ArrayList<>(rows);
            changed.set(0, new ExactLinearProgram.Constraint(rows.get(0).terms(), ONE.negate()));
            var reordered = new ArrayList<>(rows);
            Collections.swap(reordered, 0, 1);
            var extended = new ArrayList<>(rows);
            extended.add(rows.get(0));
            long held = budget.availableBytes() - (264L << 10);
            budget.reserve(held);
            try {
                // This residual space fits the saved matrix plus replay, but not
                // a second copy of all coefficients and the exact LP workspace.
                check(rows, cost, budget, null, ExactLinearProgram.Result.UNKNOWN);
                check(rows, cost, budget, saved, ExactLinearProgram.Result.OPTIMAL);
                check(extended, cost, budget, saved, ExactLinearProgram.Result.OPTIMAL);
                check(changed, cost, budget, saved, ExactLinearProgram.Result.INFEASIBLE);
                check(reordered, cost, budget, saved, ExactLinearProgram.Result.UNKNOWN);
                var foreign = new PlanningBudget(0, 2_000_000, 264L << 10, () -> false, System::nanoTime);
                check(rows, cost, foreign, saved, ExactLinearProgram.Result.UNKNOWN);
                // A new request must not invoke a cancelled former owner's
                // hooks while it has enough space to build its own matrix.
                var independent = new PlanningBudget(0, 2_000_000, 2L << 20, () -> false, System::nanoTime);
                cancelled.set(true);
                try {
                    check(rows, cost, independent, saved, ExactLinearProgram.Result.OPTIMAL);
                } finally {
                    cancelled.set(false);
                }
                long before = budget.reservedBytes();
                try (var probe = ExactLinearProgram.probe(rows, cost, budget, saved)) {
                    if (probe == null || probe.visit(1)) throw new AssertionError("Missing suspended LP");
                    cancelled.set(true);
                    probe.visit(1);
                    throw new AssertionError("Ignored cancellation");
                } catch (CancellationException expected) {
                    if (!cancelled.get()) throw expected;
                } finally {
                    cancelled.set(false);
                }
                if (budget.reservedBytes() != before) throw new AssertionError("Leaked cancelled LP");
                check(rows, cost, budget, saved, ExactLinearProgram.Result.OPTIMAL);
            } finally {
                budget.release(held);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked frozen LP");
    }

    private static CountSparseRelaxation.Snapshot freeze(List<ExactLinearProgram.Constraint> rows,
                                                         BigInteger[] cost, PlanningBudget budget) {
        try (var solver = new CountSparseRelaxation(true)) {
            var result = solver.solve(N, rows, cost, budget, 100_000, 100_000);
            if (result == null || result.phaseOneInfeasible()) throw new AssertionError("Missing cold point");
            return Objects.requireNonNull(solver.snapshot());
        }
    }

    private static void check(List<ExactLinearProgram.Constraint> rows, BigInteger[] cost, PlanningBudget budget,
                              CountSparseRelaxation.Snapshot saved, ExactLinearProgram.Result expected) {
        long before = budget.reservedBytes();
        try (var probe = ExactLinearProgram.probe(rows, cost, budget, saved)) {
            if (probe != null) while (!probe.visit(17)) {}
            var actual = probe == null ? ExactLinearProgram.Result.UNKNOWN : probe.result();
            if (actual != expected) throw new AssertionError("Expected " + expected + ", got " + actual);
            if (actual == ExactLinearProgram.Result.OPTIMAL) {
                // With zero costs and nonnegative RHS the origin is optimal.
                var x = probe.point();
                if (x.length != N || Arrays.stream(x).anyMatch(v -> v.signum() < 0))
                    throw new AssertionError("Invalid primal point");
                for (var row : rows) {
                    var sum = ExactRational.ZERO;
                    for (var term : row.terms().entrySet())
                        sum = sum.add(x[term.getKey()].multiply(ExactRational.of(term.getValue())));
                    if (sum.compareTo(ExactRational.of(row.upper())) > 0) throw new AssertionError("Broken row");
                }
            } else if (actual == ExactLinearProgram.Result.INFEASIBLE) {
                // Every coefficient is positive, so y >= 0 implies A^T y >= 0.
                var y = probe.certificate();
                var sum = ExactRational.ZERO;
                if (y.length != rows.size()) throw new AssertionError("Missing prices");
                for (int i = 0; i < y.length; i++) {
                    if (y[i].signum() < 0) throw new AssertionError("Negative price");
                    sum = sum.add(y[i].multiply(ExactRational.of(rows.get(i).upper())));
                }
                if (sum.signum() >= 0) throw new AssertionError("Nonseparating prices");
            }
        }
        if (budget.reservedBytes() != before) throw new AssertionError("Unbalanced LP reservations");
    }
}
