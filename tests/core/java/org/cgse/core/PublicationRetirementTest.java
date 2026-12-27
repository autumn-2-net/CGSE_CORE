// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.HashSet;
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
            case LIMIT -> new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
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
            if (snapshot.plan() != plan || supplied != plan.feasible() ||
                    !supplied && !plan.missing().equals(Map.of("raw", 4L))) throw new AssertionError("fixture");
            PlanVerifier.verify(supplied ? plan : plan.fundedForVerification());

            // Only the cleanup of the retired search can touch this set.
            var seen = GraphPlanningWork.class.getDeclaredField("seen");
            seen.setAccessible(true);
            var hit = new java.util.concurrent.atomic.AtomicBoolean();
            seen.set(work, new HashSet<>() {
                @Override public void clear() {
                    if (hit.compareAndSet(false, true)) throw new IllegalStateException("retire", cause);
                }
            });
            GraphPlan<String> answer = null;
            Throwable observed = null;
            try {
                answer = async ? scheduler.submit(work, budget).get(5, TimeUnit.SECONDS)
                        : PlanRetention.solve(work, budget);
            } catch (ExecutionException | RuntimeException | Error failure) {
                observed = PlanRetention.cause(failure);
            }
            if (mode == Fault.CANCEL || mode == Fault.CONFLICT || mode == Fault.ERROR) {
                if (observed != cause) throw new AssertionError("Lost " + mode, observed);
            } else if (observed != null || answer != plan)
                throw new AssertionError("Lost plan on " + mode, observed);
            if (!hit.get() || source.latest() != snapshot || compiler.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("Incorrect retirement");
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
