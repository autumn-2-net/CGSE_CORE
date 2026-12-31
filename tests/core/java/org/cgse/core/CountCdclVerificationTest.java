// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** A late physical exclusion may arrive between two original-row checks. */
public final class CountCdclVerificationTest {
    private enum Action { NONE, EXCLUDE, CANCEL, REJECT }

    private static long run(long budgetLimit, long midpoint, Action action) {
        var budget = new PlanningBudget(0, budgetLimit, 1L << 20, () -> false, System::nanoTime);
        var rows = Collections.nCopies(96, CountConflict.bound(0, ONE, false));
        var low = new BigInteger[]{ZERO};
        var high = new BigInteger[]{ONE};
        try (var solver = new CountCdcl(rows, low, high, budget)) {
            solver.preferPhases(1);
            if (midpoint == 0) {
                while (!solver.step()) {}
            } else {
                while (budget.searchWork() < midpoint) {
                    if (CountFrontierChecks.visit(budget, 1, solver::step) ||
                            solver.counts() != null || solver.infeasible())
                        throw new AssertionError("A single visit crossed the remaining original rows");
                }
                if (action == Action.CANCEL) {
                    budget.cancel();
                    try {
                        solver.step();
                        throw new AssertionError("Unobserved cancellation");
                    } catch (CancellationException expected) {
                        if (solver.counts() != null || solver.infeasible())
                            throw new AssertionError("Cancelled verification reported a result");
                    }
                    return budget.searchWork();
                }
                if (action == Action.EXCLUDE || action == Action.REJECT) {
                    // Exclude the physical proposal x=1. An out-of-domain
                    // bound has no authority to undo the trail.
                    var guard = new CountConflict(List.of(CountConflict.bound(0,
                            action == Action.EXCLUDE ? ONE : BigInteger.TWO, true)));
                    if (solver.learn(guard) != (action == Action.EXCLUDE))
                        throw new AssertionError("Wrong guard admission");
                }
                CountFrontierChecks.finish(budget, 1, solver::step);
            }
            if (!Arrays.equals(solver.counts(), action == Action.EXCLUDE ? low : high) || solver.infeasible())
                throw new AssertionError("Stale or missing Boolean candidate");
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked verification");
        }
    }

    public static void main(String[] args) {
        long cost = run(4096, 0, Action.NONE);
        long midpoint = cost - 48;
        if (run(cost, midpoint, Action.NONE) != cost || run(cost + 1, midpoint, Action.REJECT) != cost + 1)
            throw new AssertionError("Repeated paid rows across a handoff");
        run(4096, midpoint, Action.EXCLUDE);
        run(cost, midpoint, Action.CANCEL);
        try {
            run(cost - 1, midpoint, Action.NONE);
            throw new AssertionError("Unpaid final coefficient");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
        }
        System.out.println("CDCL verification suspension, late exclusions, cancellation and exact budget");
    }
}
