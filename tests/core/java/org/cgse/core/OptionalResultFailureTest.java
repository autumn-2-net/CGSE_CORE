// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.function.LongSupplier;

/** An unavailable diagnostic clock cannot demote a paid result or a full inventory proof. */
public final class OptionalResultFailureTest {
    private enum Stage { EARLY, VALIDATION, CACHE, PROOF, RETRY }

    private static final class Clock implements LongSupplier {
        final IllegalStateException fault = new IllegalStateException("diagnostic clock unavailable");
        final Stage stage;
        PlanningBudget budget;
        RequestPlanningWork<String> request;
        boolean reported, failed;
        long cacheWork;

        Clock(Stage stage) { this.stage = stage; }

        public long getAsLong() {
            if (request == null || failed) return 0;
            var snapshot = request.latest();
            if (snapshot.plan() == null) cacheWork = budget.cachePreparationWork();
            boolean fire = switch (stage) {
                case EARLY -> true;
                case VALIDATION -> budget.candidates().firstVerifiedSearchWork() >= 0;
                case CACHE -> snapshot.plan() != null && budget.cachePreparationWork() > cacheWork;
                case PROOF -> snapshot.status().originalInfeasible() && snapshot.plan() == null;
                case RETRY -> reported;
            };
            if (fire) {
                failed = true;
                throw fault;
            }
            return 0;
        }
    }

    private static void trial(Stage stage) throws Exception {
        var clock = new Clock(stage);
        var pool = new PlanningMemory(4L << 20);
        var budget = clock.budget = new PlanningBudget(stage == Stage.CACHE ? 40 : 0, 320000, 320000, 8192,
                4L << 20, () -> false, clock).memory(pool);
        if (stage == Stage.VALIDATION) budget.enableMetrics();
        var recipe = new GraphRecipe<>("P", "P", List.of(new GraphRecipe.Slot<>("I", 1)), Map.of("T", 1L));
        var compiler = new GraphCompiler<>(List.of(recipe));
        var work = clock.request = new RequestPlanningWork<>(compiler, "T", 3, Map.of("I", stage == Stage.PROOF ? 2L : 3L),
                Set.of(), null, false, false, "test", CatalystPolicy.MINIMAL, stage == Stage.RETRY, false, budget,
                () -> false, r -> clock.reported = true);
        try (var scheduler = new PlanningScheduler(1, 1, 10, 1_000_000L)) {
            try {
                if (stage == Stage.PROOF) {
                    while (!work.latest().status().originalInfeasible() && !work.advance(null)) {}
                    if (!work.latest().status().originalInfeasible() || work.latest().plan() != null)
                        throw new AssertionError("no independent proof before preview " + work.latest());
                }
                var answer = stage == Stage.RETRY || stage == Stage.PROOF ?
                        work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT)) :
                        scheduler.submit(work, budget).get(10, TimeUnit.SECONDS);
                if (stage == Stage.PROOF || stage == Stage.EARLY) throw new AssertionError("spurious plan");
                if (!answer.status().executable() || !answer.patternTimes().equals(Map.of("P", 3L)) ||
                        work.latest().plan() != answer) throw new AssertionError("changed result");
                PlanVerifier.verify(answer);
                if (stage == Stage.CACHE && answer.executionGraph() == null) throw new AssertionError("unusable execution");
                if (stage == Stage.VALIDATION && (budget.candidates().firstVerifiedSearchWork() < 0 ||
                        budget.candidates().firstVerifiedElapsedNanos() != 0)) throw new AssertionError("validation timing");
                if (work.attempts().primary() == null || (work.attempts().fallback() != null) != (stage == Stage.RETRY))
                    throw new AssertionError("attempt reports");
            } catch (ExecutionException | RuntimeException e) {
                if (stage == Stage.PROOF) {
                    if (PlanningFailure.status(e).proof() != PlanningStatus.Proof.INFEASIBLE ||
                            !work.attempts().primary().status().originalInfeasible() || !work.latest().status().originalInfeasible())
                        throw new AssertionError("lost proof", e);
                } else if (stage != Stage.EARLY || PlanRetention.cause(e) != clock.fault) throw e;
            }
            if (!clock.failed) throw new AssertionError("test did not reach " + stage);
            if (stage != Stage.EARLY && !budget.diagnostics().contains("retained_result"))
                throw new AssertionError("optional failure not recorded " + budget.diagnostics());
            if (stage == Stage.CACHE && !budget.diagnostics().contains("execution_index"))
                throw new AssertionError("wrong cache " + budget.diagnostics());
        } finally {
            // Only manually driven stops still belong to this caller.
            if (stage == Stage.RETRY || stage == Stage.PROOF) {
                work.close();
                budget.closeMemory();
            }
        }
        if (pool.used() != 0 || budget.reservedBytes() != 0 || work.activeBudget().reservedBytes() != 0 ||
                compiler.cacheMetrics().activeSearches() != 0) throw new AssertionError("leak");
    }

    public static void main(String[] args) throws Exception {
        for (var stage : Stage.values()) trial(stage);
    }
}
