// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** A decision is independent of the optional report and the fate of its scratch work. */
public final class OrderHandoffTest {
    private static void check(boolean ok, String what) { if (!ok) throw new AssertionError(what); }

    private static final List<String> MODES = List.of("control", "report", "refill", "deadline", "cleanup",
            "lateCleanup", "cancel", "early");

    private static void trial(String mode) throws Exception {
        boolean shortfall = mode.equals("refill");
        boolean release = mode.equals("cleanup") || mode.equals("lateCleanup");
        var lots = List.of(new GraphRecipe<>("make", "make",
                List.of(new GraphRecipe.Slot<>("raw", 1, 0)), Map.of("T", 1L)));
        var pool = new PlanningMemory(2L << 20);
        var budget = new PlanningBudget(0, 300000, 300000, 8192, 2L << 20,
                () -> false, System::nanoTime, true).memory(pool);
        var reports = new AtomicInteger();
        var closes = new AtomicInteger();
        var request = new RequestPlanningWork<>(new GraphCompiler<>(lots), "T", 4, Map.of("raw", shortfall ? 3L : 4L),
                Set.of(), null, false, false, "test", CatalystPolicy.MINIMAL, true, false, budget,
                () -> false, report -> {
                    reports.incrementAndGet();
                    switch (mode) {
                        case "report", "refill" -> throw new IllegalStateException("report sink unavailable");
                        case "deadline" -> throw new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT);
                        case "cancel" -> budget.cancel();
                    }
                });
        try {
            if (mode.equals("early")) {
                var failure = new IllegalStateException("no conclusion yet");
                var field = RequestPlanningWork.class.getDeclaredField("current");
                field.setAccessible(true);
                field.set(request, new PlanningScheduler.Work<GraphPlan<String>>() {
                    public boolean advance(PlanningScheduler.Slice slice) { throw failure; }
                    public GraphPlan<String> result() { throw new AssertionError("read unfinished result"); }
                });
                try { request.advance(null); throw new AssertionError("lost operational failure"); }
                catch (IllegalStateException expected) { if (expected != failure) throw expected; }
                return;
            }
            GraphPlan<String> plan;
            try { plan = request.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)); }
            catch (CancellationException cancelled) {
                if (!mode.equals("cancel")) throw cancelled;
                return;
            }
            check(!mode.equals("cancel"), "cancelled while reporting");
            check(reports.get() == 1, "duplicate reporting or retrieval");
            if (release) {
                // Insert a failing resource on the real, already finished request.
                var field = RequestPlanningWork.class.getDeclaredField("current");
                field.setAccessible(true);
                check(field.get(request) == null, "active delegate");
                field.set(request, new PlanningScheduler.Work<GraphPlan<String>>() {
                    public boolean advance(PlanningScheduler.Slice slice) { throw new AssertionError(); }
                    public GraphPlan<String> result() { throw new AssertionError(); }
                    public void close() {
                        closes.incrementAndGet();
                        if (mode.equals("lateCleanup")) throw new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
                        throw new IllegalStateException("cleanup failed");
                    }
                });
                try (var scheduler = new PlanningScheduler(1, 1, 1, 1000000)) {
                    var delivered = scheduler.submit(request, budget).get(10, TimeUnit.SECONDS);
                    check(closes.get() == 1 && scheduler.pendingRequests() == 0 && pool.used() == 0, "early release");
                    check(delivered == plan, "completion identity");
                }
            }
            if (shortfall) {
                check(plan.conditionalPreview() && plan.missing().equals(Map.of("raw", 1L)), "wrong bill");
                PlanVerifier.verify(plan.fundedForVerification());
            } else {
                check(plan.feasible() && plan.patternTimes().equals(Map.of("make", 4L)), "result lost");
                PlanVerifier.verify(plan);
            }
            var log = request.attempts();
            check(log.primary().stoppedBy() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong primary");
            check(log.fallback() != null && log.fallback().stoppedBy() == null &&
                    !log.fallback().fullInfeasibilityProven(), "diagnostic failure changed search scope");
            if (!mode.equals("control")) check(budget.diagnostics().contains(release ? "cleanup" : "report"), "missing failure note");
        } finally {
            if (!release) request.close();
            budget.closeMemory();
            check(pool.used() == 0, "memory account");
        }
    }

    public static void main(String[] args) throws Exception {
        for (String name : args.length == 0 ? MODES : List.of(args)) trial(name);
    }
}
