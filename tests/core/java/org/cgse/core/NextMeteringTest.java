// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static org.cgse.core.PlanningCostTrace.Origin.*;
import static org.cgse.core.PlanningCostTrace.Stage.*;

/** One deterministic worker, no recipe-order or timing dependencies. */
public final class NextMeteringTest {
    public static void main(String[] args) {
        var legacy = new PlanningBudget(0, 1, 2, 0, 1024, () -> false, () -> 0);
        check(!legacy.metricsEnabled(), "unobserved request retained a profile");
        check(!legacy.independentSolve(() -> false).metricsEnabled(), "unobserved attempt retained a profile");
        for (boolean historical : java.util.List.of(false, true)) {
            var abi = new PlanningBudget(0, 1, 2, 0, 1024, () -> false, () -> 0, historical);
            check(abi.metricsEnabled() && abi.acyclicUnitFlow() == legacy.acyclicUnitFlow(), "binary constructor");
        }
        legacy.enableMetrics();
        check(legacy.independentSolve(() -> false).metricsEnabled(), "observed request lost retry attribution");
        legacy.phase(PlanningBudget.Phase.SNAPSHOT);
        legacy.compilationCheck();
        check(legacy.pipelineMetrics().costs().get(new PlanningCostTrace.Context(UNATTRIBUTED, SNAPSHOT))
                .compilationTicks() == 16, "legacy attribution");
        var budget = new PlanningBudget(0, 1, 2, 0, 1024, () -> false, () -> 0, true);
        budget.phase(PlanningBudget.Phase.SNAPSHOT);
        budget.compilationScan();
        budget.phase(PlanningBudget.Phase.BUILD);
        budget.compilationCheck();
        budget.reserve(64);
        budget.release(64);
        try (var counts = budget.trace(INTEGER_COUNTS, SEARCH)) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            try (var scheduling = budget.trace(SCHEDULE)) {
                budget.check();
                throw new AssertionError("expected schedule exhaustion");
            }
        } catch (PlanningBudget.Exhausted failure) {
            check(failure.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "limit");
        }
        var result = budget.nextMetrics();
        var costs = result.pipeline().costs();
        check(costs.get(new PlanningCostTrace.Context(UNATTRIBUTED, SNAPSHOT)).compilationTicks() == 4, "snapshot");
        check(costs.get(new PlanningCostTrace.Context(UNATTRIBUTED, PREPARE)).compilationTicks() == 16, "build");
        check(costs.get(new PlanningCostTrace.Context(INTEGER_COUNTS, SEARCH)).searchTicks() == 4, "counts");
        check(costs.get(new PlanningCostTrace.Context(INTEGER_COUNTS, SCHEDULE)).searchTicks() == 16, "schedule");
        check(result.lastLimit().context().stage() == SCHEDULE && result.peakReservedBytes() == 64 &&
                result.firstVerifiedElapsedNanos() == -1, "schedule exit");
        var retry = budget.independentSolve(() -> false);
        check(retry.metricsEnabled() && retry.nodes() == 0 && retry.nextMetrics().lastLimit() == null, "retry");
        try (var counts = retry.trace(INTEGER_COUNTS, SEARCH)) {
            retry.charge(2);
            throw new AssertionError("expected count exhaustion");
        } catch (PlanningBudget.Exhausted failure) {
            check(retry.nextMetrics().lastLimit().context().stage() == SEARCH, "counts exit");
        }
        check(budget.nextMetrics().lastLimit().context().stage() == SCHEDULE, "independent attempts");
        var verified = retry.independentSolve(() -> false);
        try (var validation = verified.trace(INTEGER_COUNTS, VERIFY)) {
            verified.check();
            verified.observeCandidate(PlanningBudget.CandidateOrigin.INTEGER_COUNTS)
                    .finish(PlanningBudget.CandidateOutcome.ACCEPTED);
        }
        var accepted = verified.nextMetrics();
        check(accepted.firstVerifiedElapsedNanos() == 0 && accepted.lastLimit() == null, "verified time");
        check(accepted.pipeline().costs().get(new PlanningCostTrace.Context(INTEGER_COUNTS, VERIFY))
                .searchTicks() == 16, "verification");
        System.out.println("NEXT metering passed: legacy, capture, model, count, schedule, independent limits");
    }

    private static void check(boolean valid, String message) {
        if (!valid) throw new AssertionError(message);
    }
}
