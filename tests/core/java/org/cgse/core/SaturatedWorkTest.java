// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Compilation reaching the arithmetic sentinel retires only its own grant. */
public final class SaturatedWorkTest {
    private static void refused(Runnable action) {
        try {
            action.run();
            throw new AssertionError("Saturated account reopened");
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.SEARCH_LIMIT ||
                    !limit.getMessage().contains("compilation_work_accounting_overflow")) throw limit;
        }
    }

    public static void main(String[] args) {
        for (boolean direct : new boolean[]{false, true}) {
            var budget = new PlanningBudget(0, 7, Long.MAX_VALUE, 1, 16L << 20, () -> false, System::nanoTime);
            long before = budget.threadTicks();
            if (direct) {
                refused(() -> budget.compilationCharge(Long.MAX_VALUE));
            } else {
                budget.compilationCharge(Long.MAX_VALUE / PlanningBudget.WORK_SCALE);
                for (int i = 0; i < 3; i++) budget.compilationScan();
                // The ledger advertises whole units. Three fractional scans fit,
                // but a fourth would cross the reserved overflow sentinel.
                if (budget.workRejected() || budget.remainingCompilationWork() != 0 ||
                        budget.admittedTicks(true) != Long.MAX_VALUE - 3)
                    throw new AssertionError("Fractional capacity was misreported");
                refused(budget::compilationScan);
            }
            refused(() -> budget.compilationCharge(1));
            refused(() -> budget.compilationCharge(0));
            if (budget.remainingCompilationWork() != 0 || budget.threadTicks() - before != Long.MAX_VALUE ||
                    budget.compilationWork() != PlanningBudget.units(Long.MAX_VALUE))
                throw new AssertionError("Saturated compilation grant or worker debit");
            if (budget.remainingWork() != 7 || !budget.tryCacheCharge(1)) throw new AssertionError("Foreign debit");
            budget.charge(1);
            if (budget.searchWork() != 1 || budget.remainingWork() != 6 || budget.remainingCompilationWork() != 0)
                throw new AssertionError("Other account revived compilation");
        }
    }
}
