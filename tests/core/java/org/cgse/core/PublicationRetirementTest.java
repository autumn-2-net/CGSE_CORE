// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;

/** A completed owner is still authoritative when retirement fails.
 * A hard signal must settle the future exceptionally, including when wrapped. */
public final class PublicationRetirementTest {
    enum Fault { REPORT, LIMIT, CANCEL, CONFLICT, ERROR }

    private static Throwable trigger(Fault mode) {
        return switch (mode) {
            case REPORT -> new IllegalStateException("optional cleanup");
            case LIMIT -> new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT);
            case CANCEL -> new CancellationException("user");
            case CONFLICT -> new PlanChannel.Conflict();
            case ERROR -> new AssertionError("invariant");
        };
    }

    private static void attempt(boolean async, boolean supplied, Fault mode) throws Exception {
        var cause = trigger(mode);
        var compiler = new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                List.of(new GraphRecipe.Slot<>("raw", 1L)), Map.of("part", 1L))));
        var pool = new PlanningMemory(16L << 20);
        var budget = new PlanningBudget(0, 1_000_000, () -> false).memory(pool);
        var work = new GraphPlanner<>(compiler).begin("part", 4,
                supplied ? Map.of("raw", 4L) : Map.of(), false, false, budget);
        try (var scheduler = new PlanningScheduler(1, 2, 16, 1_000_000)) {
            while (!work.step()) {}
            PlanningSnapshot.Source<String> source = work.updates();
            var snapshot = source.latest();
            var plan = work.result();
            if (snapshot.plan() != plan || supplied != plan.status().executable() ||
                    !supplied && !plan.missing().equals(Map.of("raw", 4L))) throw new AssertionError("fixture");
            PlanVerifier.verify(supplied ? plan : plan.fundedForVerification());

            var answer = async ? scheduler.submit(work, budget).get(5, TimeUnit.SECONDS)
                    : PlanRetention.solve(work, budget);
            if (answer != plan || source.latest() != snapshot || compiler.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("Incorrect retirement");

            var fault = new IllegalStateException("retire", cause);
            var retirement = PlanRetention.cleanupFailure(work, budget, plan, null, fault);
            boolean hard = mode == Fault.CANCEL || mode == Fault.CONFLICT || mode == Fault.ERROR;
            if (hard) {
                if (PlanRetention.cause(retirement) != cause) throw new AssertionError("Lost " + mode, retirement);
            } else if (retirement != null || !budget.diagnostics().contains("cleanup")) {
                throw new AssertionError("Lost plan on " + mode, retirement);
            }

            // A Work returning precisely the same plan cannot borrow this owner's
            // approval. Its real close failure must reach the caller in both APIs.
            var foreign = new PlanningScheduler.Work<GraphPlan<String>>() {
                public boolean advance(PlanningScheduler.Slice slice) { return true; }
                public GraphPlan<String> result() { return plan; }
                public void close() { throw fault; }
            };
            var account = new PlanningBudget(0, 1_000_000, () -> false).memory(pool);
            Throwable observed = null;
            try {
                if (async) scheduler.submit(foreign, account).get(5, TimeUnit.SECONDS);
                else PlanRetention.solve(foreign, account);
            } catch (ExecutionException | RuntimeException | Error failure) {
                observed = PlanRetention.cause(failure);
            } finally {
                account.closeMemory();
            }
            if (observed != (hard ? cause : fault) || source.latest() != snapshot)
                throw new AssertionError("foreign approval on " + mode, observed);
        } finally {
            work.close();
            budget.closeMemory();
        }
        if (pool.used() != 0 || budget.reservedBytes() != 0) throw new AssertionError("Unreleased workspace");
    }

    public static void main(String[] args) throws Exception {
        for (boolean async : List.of(false, true))
            for (boolean supplied : List.of(false, true))
                for (var mode : Fault.values()) attempt(async, supplied, mode);
    }
}
