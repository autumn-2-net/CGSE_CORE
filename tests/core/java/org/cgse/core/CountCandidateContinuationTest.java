// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** Move or interrupt the real owner at every observable boundary up to publication. */
public final class CountCandidateContinuationTest {
    private enum Action { MOVE, CANCEL, EXHAUST }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int visits = 1; ; visits++) {
                if (!exercise(visits, Action.MOVE, worker)) {
                    if (visits == 1) throw new AssertionError("no interruptible frontier");
                    return;
                }
                exercise(visits, Action.CANCEL, worker);
                exercise(visits, Action.EXHAUST, worker);
            }
        } finally {
            worker.shutdownNow();
        }
    }

    private static boolean exercise(int visits, Action action, ExecutorService worker) throws Exception {
        var recipe = HistoricalFixtures.r("craft", Map.of("raw", 1L), Map.of("goal", 1L));
        var stock = Map.of("raw", 1L);
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        try (var search = new IntegerCountSearch<>(new GraphCompiler<>(List.of(recipe)), "goal", 1,
                stock, Map.of(), Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
            for (int i = 0; i < visits; i++) {
                boolean done = CountFrontierChecks.visit(budget, 1, search::step);
                if (done || search.result() != null) {
                    if (action != Action.MOVE || search.result() == null || search.infeasible())
                        throw new AssertionError("inconsistent publication boundary");
                    PlanVerifier.verify(search.result());
                    PlanVerifier.verifyRuntimeInventory(search.result());
                    return false;
                }
            }
            long paid = budget.searchWork();
            switch (action) {
                case MOVE -> {
                    worker.submit(() -> CountFrontierChecks.finish(budget, 1, search::step)).get(30, TimeUnit.SECONDS);
                    var plan = search.result();
                    if (budget.searchWork() < paid || plan == null || !plan.status().executable())
                        throw new AssertionError("continued candidate or work lost");
                    var summary = HistoricalFixtures.summary(plan.steps(), Map.of(recipe.id(), recipe));
                    HistoricalFixtures.verify(
                            new HistoricalFixtures.Fixture("handoff", List.of(recipe), stock, "goal", 1, true), summary);
                }
                case CANCEL -> {
                    budget.cancel();
                    try { search.step(); throw new AssertionError("cancel ignored"); }
                    catch (CancellationException expected) {}
                }
                case EXHAUST -> {
                    budget.charge(budget.remainingWork());
                    try { search.step(); throw new AssertionError("limit ignored"); }
                    catch (PlanningBudget.Exhausted limit) {
                        if (limit.limit() != PlanningStatus.Stop.SEARCH_LIMIT) throw limit;
                    }
                }
            }
            if (action != Action.MOVE && (search.result() != null || search.infeasible()))
                throw new AssertionError("unfinished search promoted at " + visits);
            return true;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("lost workspace at " + visits);
        }
    }
}
