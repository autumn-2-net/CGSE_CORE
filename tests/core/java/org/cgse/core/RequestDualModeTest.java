// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/** Single-worker mode routing with real ordinary/captured probes and controlled handoffs. */
public final class RequestDualModeTest {
    private static final String TARGET = "part";
    private static final long WORK = 6_000_000;
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make",
            List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of(TARGET, 1L));

    public static void main(String[] args) throws Exception {
        settings();
        for (boolean captured : List.of(false, true)) {
            direct(captured);
            transition(captured);
        }
        exits();
        System.out.println("RequestDualModeTest PASS");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, WORK, WORK, 8192, 128L << 20, () -> false, System::nanoTime);
    }

    private static RequestPlanningWork<String> request(PlanningBudget budget, boolean captured, long raw, boolean less) {
        var candidate = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("raw", 1), null, false);
        var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1, List.of(candidate))),
                List.of(new CapturedRecipe.Amount<>(TARGET, 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)));
        return new RequestPlanningWork<>(captured ? null : new GraphCompiler<>(List.of(MAKE)), captured ? catalog : null,
                TARGET, 7, raw == 0 ? Map.of() : Map.of("raw", raw), Set.of(), null, true, less,
                less ? "CRAFT_LESS" : "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false,
                budget, () -> false, ignored -> {});
    }

    private static void settings() {
        var b = budget();
        check(b.acyclicUnitFlow() && b.sameUnit("x", "y") && !b.sameUnit(1L, 2L), "default units");
        check(new PlanningBudget(0, WORK, () -> false).acyclicUnitFlow(), "common default");
        check(!budget().acyclicUnitFlow(false).independentSolve(() -> false).acyclicUnitFlow(), "disabled retry");
        b.acyclicUnitFlow(true).unitCompatibility((x, y) -> x instanceof Long && y instanceof Long);
        var child = budget().shareMemory(b);
        b.stopAttempt();
        var second = b.independentSolve(() -> false);
        for (var copy : List.of(child, second)) {
            check(copy.acyclicUnitFlow() && copy.sameUnit(1L, 2L) && !copy.sameUnit("x", "y"), "unit contract");
            copy.charge(1);
        }
        check(b.searchWork() == 0, "independent counters");
    }

    private static void direct(boolean captured) throws Exception {
        for (long raw : new long[]{0, 3, 7}) {
            var b = budget();
            var request = request(b, captured, raw, raw == 3).graphMode(GraphMode.ACYCLIC);
            try (var scheduler = new PlanningScheduler(1, 4, 16, 1_000_000)) {
                var plan = scheduler.submit(request, b).get(10, TimeUnit.SECONDS);
                var first = request.attempts().primary();
                check(first.mode() == GraphMode.ACYCLIC && !first.status().originalInfeasible(), "direct mode");
                check(!request.fallbackMode() && request.attempts().fallback() == null &&
                        request.costs().fallback() == null, "no nested recovery");
                if (raw == 0) {
                    check(plan.status().conditionalPreview() && first.status().model() == PlanningStatus.Model.RESTRICTED &&
                            plan.missing().equals(Map.of("raw", 7L)), "conditional refill");
                } else {
                    check(plan.status().plan() == (raw == 7 ? PlanningStatus.Plan.FUNDED : PlanningStatus.Plan.PARTIAL) && plan.amount() == raw,
                            "restricted amount " + plan.amount() + " / " + raw);
                    PlanVerifier.verify(plan);
                }
            }
            check(b.reservedBytes() == 0, "direct release");
        }
        var b = budget();
        try (var owner = new Owner(request(b, captured, 7, false).graphMode(GraphMode.ACYCLIC))) {
            var work = owner.work();
            var limit = new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT);
            try { work.limited(limit); throw new AssertionError("retried explicit ACYCLIC"); }
            catch (PlanningBudget.Exhausted ex) { check(ex == limit && work.costs().fallback() == null, "direct limit"); }
        }
    }

    private static void transition(boolean captured) {
        var clock = new AtomicLong();
        var b = new PlanningBudget(0, WORK, WORK, 8192, 128L << 20, () -> false, clock::get);
        b.charge(17);
        b.compilationCharge(13);
        clock.set(101);
        try (var owner = new Owner(request(b, captured, 3, true))) {
            var work = owner.work();
            var plan = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
            check(work.fallbackMode() && plan.status().executable() && plan.amount() == 3, "fallback craft less");
            PlanVerifier.verify(plan);
            var a = work.attempts();
            check(a.primary().status().stop() == PlanningStatus.Stop.SEARCH_LIMIT && a.fallback().mode() == GraphMode.ACYCLIC,
                    "mode outcomes");
            check(a.primary().status().stop() == PlanningStatus.Stop.SEARCH_LIMIT && a.totalElapsedNanos() == 101, "limits");
            var c = work.costs();
            check(c.primary().searchWork() == 17 && c.primary().compilationWork() == 13, "full cost");
            check(c.totalSearchWork() == 17 + c.fallback().searchWork() &&
                    c.totalCompilationWork() == 13 + c.fallback().compilationWork(), "total cost");
            check(work.limited(new PlanningBudget.Exhausted()) == plan, "late limit replaced witness");
        }
    }

    private static void exits() {
        var b = budget();
        try (var owner = new Owner(request(b, false, 0, false))) {
            var work = owner.work();
            while (!work.latest().status().originalInfeasible()) check(!work.advance(null), "expected a live proof");
            check(work.latest().plan() == null, "expected a proof-only interval");
            try { work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT)); throw new AssertionError(); }
            catch (PlanningFailure proof) {
                var report = work.attempts().primary();
                check(proof.status().proof() == PlanningStatus.Proof.INFEASIBLE && report.status().originalInfeasible() &&
                        report.status().stop() == PlanningStatus.Stop.TIMEOUT && report.status().preview() == false &&
                        work.costs().fallback() == null, "proof separate from optimization timeout");
            }
        }
        b = budget();
        try (var owner = new Owner(request(b, false, 7, false))) {
            var work = owner.work();
            b.compilationCharge(b.remainingCompilationWork());
            while (work.activeBudget() == b) check(!work.advance(null), "no second account");
            check(work.attempts().primary().status().stop() == PlanningStatus.Stop.SEARCH_LIMIT, "wrong refusal");
            b.cancel();
            try { work.activeBudget().checkpoint(); throw new AssertionError("cancel lost"); }
            catch (CancellationException expected) { /* cancellation is not a proof */ }
        }
        b = new PlanningBudget(0, 1, 1, 0, 1024, () -> false, System::nanoTime);
        try (var owner = new Owner(request(b, false, 7, false))) {
            var work = owner.work();
            var limit = new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT, "original");
            try { work.limited(limit); throw new AssertionError("failed recovery succeeded"); }
            catch (PlanningBudget.Exhausted reported) {
                check(limit == reported && work.attempts().fallback().lastObservedLimit() != null, "primary failure lost " + reported + " " + work.attempts());
            }
        }
        try (var owner = new Owner(request(budget(), false, 7, false))) {
            var work = owner.work();
            var limit = new PlanningBudget.Exhausted(PlanningStatus.Stop.QUEUE_LIMIT);
            try { work.limited(limit); throw new AssertionError("retried queue failure"); }
            catch (PlanningBudget.Exhausted reported) { check(limit == reported && work.costs().fallback() == null, "queue"); }
        }
    }

    private record Owner(RequestPlanningWork<String> work) implements AutoCloseable {
        public void close() { work.close(); }
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
