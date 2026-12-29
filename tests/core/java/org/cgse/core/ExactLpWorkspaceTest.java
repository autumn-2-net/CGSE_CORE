// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** Full-coordinate column pricing, sparse storage and certificate scope at actual resource boundaries. */
public final class ExactLpWorkspaceTest {
    private static ExactLinearProgram.Constraint row(Map<Integer, BigInteger> terms, long rhs) {
        return new ExactLinearProgram.Constraint(terms, valueOf(rhs));
    }

    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
    }

    private static void verify(ExactRational[] x, ExactRational[] y, List<ExactLinearProgram.Constraint> rows,
                               BigInteger[] objective, long optimum) {
        if (x == null || y == null || x.length != objective.length || y.length != rows.size())
            throw new AssertionError("Incomplete primal or dual");
        ExactRational[] sums = new ExactRational[x.length];
        Arrays.fill(sums, ExactRational.ZERO);
        ExactRational bound = ExactRational.ZERO, attained = ExactRational.ZERO;
        for (int r = 0; r < rows.size(); r++) {
            var constraint = rows.get(r);
            if (y[r].signum() < 0) throw new AssertionError("Negative dual");
            bound = bound.add(y[r].multiply(ExactRational.of(constraint.upper())));
            ExactRational amount = ExactRational.ZERO;
            for (var term : constraint.terms().entrySet()) {
                int i = term.getKey();
                var a = ExactRational.of(term.getValue());
                amount = amount.add(a.multiply(x[i]));
                sums[i] = sums[i].add(a.multiply(y[r]));
            }
            if (amount.compareTo(ExactRational.of(constraint.upper())) > 0) throw new AssertionError("Row " + r);
        }
        for (int i = 0; i < x.length; i++) {
            var cost = ExactRational.of(objective[i]);
            if (x[i].signum() < 0 || sums[i].compareTo(cost) < 0) throw new AssertionError("Column " + i);
            attained = attained.add(cost.multiply(x[i]));
        }
        if (!bound.equals(attained) || !attained.equals(ExactRational.of(valueOf(optimum))))
            throw new AssertionError("Objective mismatch");
    }

    // The improving column may be first or last. Until it has been priced,
    // the empty master gives a spurious contradiction for either RHS.
    private static long wide(int active, boolean impossible, long work, long memory, boolean completes) {
        int n = 4097;
        var costs = new BigInteger[n];
        Arrays.fill(costs, ZERO);
        costs[active] = ONE;
        var rows = List.of(row(Map.of(active, ONE), 5), row(Map.of(active, ONE.negate()), impossible ? -6 : -4));
        var budget = budget(work, memory);
        try (var lp = new ExactLinearProgram(n, rows, costs, budget)) {
            try {
                CountFrontierChecks.finish(budget, 64, lp::step);
                if (!completes) {
                    if (lp.result() != ExactLinearProgram.Result.UNKNOWN || lp.point() != null || lp.certificate() != null)
                        throw new AssertionError("Resource refusal became a conclusion");
                } else if (impossible) {
                    if (lp.result() != ExactLinearProgram.Result.INFEASIBLE) throw new AssertionError("Missing contradiction");
                    var proof = CountProof.certificate("original", n, rows, List.of(), lp.certificate(), true);
                    if (CountProof.verify(proof, 1_000_000) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("Unverified column proof");
                } else {
                    if (lp.result() != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("Missing wide point");
                    verify(lp.point(), lp.optimumDual(), rows, costs, 5);
                }
            } catch (PlanningBudget.Exhausted stop) {
                if (completes || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT ||
                        lp.point() != null || lp.certificate() != null) throw stop;
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("LP workspace leak");
        }
        return budget.searchWork();
    }

    private static void pricing(int n, boolean chain) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var cost = new BigInteger[n];
        for (int j = 0; j < n; j++) {
            cost[j] = !chain || j == 0 ? ONE : ZERO;
            if (chain && j + 1 < n) rows.add(row(Map.of(j, ONE, j + 1, ONE.negate()), 0));
            else rows.add(row(Map.of(j, ONE), 1));
        }
        var budget = budget(8_000_000, 64L << 20);
        try (var master = new ExactColumnProgram(rows, cost, chain ? 2L * n - 1 : n, budget)) {
            CountFrontierChecks.finish(budget, 300, master::step);
            if (master.result() != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("Column coverage");
            verify(master.point(), master.dual(), rows, cost, chain ? 1 : n);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Master leak");
        }
    }

    private static void sparse() {
        int n = 1031;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var cost = new BigInteger[n];
        Arrays.fill(cost, ZERO);
        cost[n - 1] = ONE;
        for (int j = 0; j < n; j++) rows.add(row(Map.of(j, ONE), j + 1));
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, cancelled::get, System::nanoTime);
        for (boolean stop : new boolean[]{false, true}) {
            try (var lp = new ExactRevisedProgram(n, rows, cost, budget)) {
                if (lp.step()) throw new AssertionError("No sparse frontier");
                cancelled.set(stop);
                while (!lp.step()) {}
                if (stop || lp.result() != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("Sparse result");
                verify(lp.point(), lp.optimumDual(), rows, cost, n);
            } catch (CancellationException ex) {
                if (!stop) throw ex;
            } finally {
                if (budget.reservedBytes() != 0) throw new AssertionError("Sparse leak");
            }
        }
    }

    public static void main(String[] args) {
        for (int active : new int[]{0, 4096}) for (boolean impossible : new boolean[]{false, true}) {
            long exact = wide(active, impossible, 1_000_000, 1L << 20, true);
            wide(active, impossible, exact, 1L << 20, true);
            wide(active, impossible, exact - 1, 1L << 20, false);
            wide(active, impossible, 1_000_000, 64L << 10, false);
        }
        sparse();
        pricing(35, true);
        pricing(195, false);
        if (ExactRevisedProgram.workspace(32, Integer.MAX_VALUE / 2, 0) != Long.MAX_VALUE ||
                ExactRevisedProgram.workspace(2, 2, Long.MAX_VALUE) != Long.MAX_VALUE ||
                ExactLinearProgram.denseBytes(1 << 29, 1 << 29) != Long.MAX_VALUE)
            throw new AssertionError("Workspace overflow");
    }
}
