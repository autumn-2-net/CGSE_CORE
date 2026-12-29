// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Exercise real owner yields. No test-only deadlines or state mutation in the search. */
final class CountFrontierChecks {
    private CountFrontierChecks() {}

    static void finish(CountViewSearch search, PlanningBudget budget, long units) {
        do {
            search.resume();
            visit(budget, units, search::step);
        } while (search.counts() == null && !search.infeasible() && search.retained());
    }

    static int finish(CountContinuation search, PlanningBudget budget, long units,
                      java.util.concurrent.ExecutorService worker) throws Exception {
        if (units == Long.MAX_VALUE) {
            while (!search.step()) {}
            return 0;
        }
        int turns = 0;
        while (!(worker == null ? visit(budget, units, search::step)
                : worker.submit(() -> visit(budget, units, search::step)).get(30, java.util.concurrent.TimeUnit.SECONDS)))
            turns++;
        return turns;
    }

    static boolean visit(PlanningBudget budget, long units, java.util.function.BooleanSupplier frontier) {
        var queue = new AnytimeQueue(budget);
        queue.add(frontier, Math.multiplyExact(units, PlanningBudget.WORK_SCALE), 0);
        try (var turn = queue.select().begin()) {
            do { if (frontier.getAsBoolean()) return true; } while (!turn.yielded());
        }
        return false;
    }

    static int finish(PlanningBudget budget, long units, java.util.function.BooleanSupplier frontier) {
        int turns = 0;
        while (!visit(budget, units, frontier)) turns++;
        return turns;
    }

    static int finish(CountContinuation.WithProof search, PlanningBudget budget, long initialTicks) {
        if (initialTicks == 0) {
            while (!search.step()) {}
            return 0;
        }
        var services = new AnytimeQueue(budget);
        services.add(search, initialTicks, 0);
        int pauses = 0;
        for (;;) {
            try (var turn = services.select().begin()) {
                long start = budget.serviceTicks();
                do {
                    if (search.step()) return pauses;
                } while (!turn.yielded() && budget.serviceTicks() - start < initialTicks * PlanningBudget.WORK_SCALE);
            }
            long before = budget.threadSearchTicks();
            if (search.counts() != null || search.infeasible())
                throw new AssertionError("Unfinished frontier exposed a conclusion");
            if (budget.threadSearchTicks() != before)
                throw new AssertionError("Polling an interrupted frontier charged work");
            pauses++;
        }
    }
}
