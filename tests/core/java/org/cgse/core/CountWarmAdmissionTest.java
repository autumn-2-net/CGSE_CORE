// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** The frozen matrix stays funded by its original lease during sparse LP replay. */
public final class CountWarmAdmissionTest {
    private static final int N = 128;

    public static void main(String[] args) {
        for (boolean append : new boolean[]{false, true}) {
            long paid = warmRay(256, 16, append, 2_000_000, false);
            if (warmRay(256, 16, append, paid, true) != paid) throw new AssertionError("Visit-dependent work");
        }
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
                    if (probe == null || LpTurns.visit(budget, probe::step)) throw new AssertionError("Missing suspended LP");
                    cancelled.set(true);
                    LpTurns.visit(budget, probe::step);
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

    private static long warmRay(int n, int width, boolean append, long cap, boolean sliced) {
        var cost = new BigInteger[n];
        Arrays.fill(cost, ZERO);
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) {
            var row = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < width; j++) row.put((i + j) % n, j == 0 ? TWO : ONE);
            rows.add(new Constraint(row, ONE));
        }
        var b = new PlanningBudget(0, cap, 64L << 20, () -> false, System::nanoTime);
        try (var source = new CountSparseRelaxation(true)) {
            var root = source.solve(n, List.copyOf(rows), cost, b);
            if (root == null || root.phaseOneInfeasible()) throw new AssertionError("parent missing");
            // All terms are nonnegative, so both child variants are impossible.
            if (append) rows.add(new Constraint(Map.of(0, ONE), ONE.negate()));
            else rows.set(0, new Constraint(rows.get(0).terms(), ONE.negate()));
            try (var saved = source.snapshot();
                 var child = ExactLinearProgram.probe(List.copyOf(rows), cost, b, saved)) {
                if (saved == null || child == null) throw new AssertionError("rejected a funded warm probe");
                while (!(sliced ? LpTurns.visit(b, child::step) : child.step())) b.checkpoint();
                if (child.result() != ExactLinearProgram.Result.INFEASIBLE) throw new AssertionError("lost ray");
                var proof = CountProof.certificate("warm", n, rows, List.of(), child.certificate(), true);
                if (CountProof.verify(proof, 50_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("invalid ray");
                return b.searchWork();
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    private static CountSparseRelaxation.Snapshot freeze(List<ExactLinearProgram.Constraint> rows,
                                                         BigInteger[] cost, PlanningBudget budget) {
        try (var solver = new CountSparseRelaxation(true)) {
            var result = solver.solve(N, rows, cost, budget);
            if (result == null || result.phaseOneInfeasible()) throw new AssertionError("Missing cold point");
            return Objects.requireNonNull(solver.snapshot());
        }
    }

    private static void check(List<ExactLinearProgram.Constraint> rows, BigInteger[] cost, PlanningBudget budget,
                              CountSparseRelaxation.Snapshot saved, ExactLinearProgram.Result expected) {
        long before = budget.reservedBytes();
        try (var probe = ExactLinearProgram.probe(rows, cost, budget, saved)) {
            if (probe != null) while (!LpTurns.visit(budget, probe::step)) {}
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
