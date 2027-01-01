// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;

import static org.cgse.core.PlanningStatus.Stop.*;

public final class ProgressiveSubmissionTest {
    private static void check(boolean condition, String msg) {
        if (!condition) throw new AssertionError(msg);
    }

    public static void main(String[] args) throws Exception {
        for (int workers : new int[]{1, 3}) {
            for (boolean funded : new boolean[]{false, true}) {
                duringSearch(workers, funded, false);
                duringSearch(workers, funded, true);
            }
        }
        metadata();
        secondAttempt();
        limited();
        suspended(new CancellationException(), false);
        suspended(new CancellationException(), true);
        suspended(new PlanChannel.Conflict(), true);
        suspended(new AssertionError("worker failure"), true);
    }

    private static RequestPlanningWork<String> order(PlanningBudget b, boolean funded) {
        return order(b, funded ? Map.of("raw", 10L) : Map.of(), false);
    }

    private static RequestPlanningWork<String> order(PlanningBudget b, Map<String, Long> stock, boolean craftLess) {
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 2)), Map.of("book", 1L));
        return new RequestPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "book", 5,
                stock, Set.of(), null, false, craftLess,
                "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, b, () -> false, ignored -> {});
    }

    private static void verify(GraphPlan<String> p, boolean funded) {
        check(p.status().executable() == funded && p.amount() == 5, "wrong delivery");
        check(p.missing().equals(funded ? Map.of() : Map.of("raw", 10L)), "wrong shortfall");
        var replay = funded ? p : p.fundedForVerification();
        PlanVerifier.verify(replay);
        PlanVerifier.verifyRuntimeInventory(replay);
    }

    private static void await(CountDownLatch latch) {
        try {
            if (!latch.await(10, TimeUnit.SECONDS)) throw new AssertionError("stalled publication");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    // Park at the first cancellation checkpoint after a real physical publication.
    // The host must still be able to observe it, even on a one-worker scheduler.
    private static void duringSearch(int workers, boolean funded, boolean cancel) throws Exception {
        var arrived = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var source = new AtomicReference<PlanningSnapshot.Source<String>>();
        var host = Thread.currentThread();
        BooleanSupplier gate = () -> {
            if (Thread.currentThread() != host && source.get() != null && source.get().latest().plan() != null) {
                arrived.countDown();
                await(release);
            }
            return false;
        };
        var b = new PlanningBudget(0, 1_000_000, gate);
        b.enableAlgorithmMetrics();
        var request = order(b, funded);
        source.set(request.updates());
        try (var scheduler = new PlanningScheduler(workers, 2, 2, Long.MAX_VALUE)) {
            var live = scheduler.submitProgressive(request, b);
            try {
                await(arrived);
                var first = live.poll();
                check(first.status().run() == PlanningStatus.Run.RUNNING, "poll waited for finalization");
                verify(first.plan(), funded);
                var times = live.timing();
                check(times.firstVerifiedNanos() >= 0 && times.firstVisibleNanos() >= times.firstVerifiedNanos()
                        && times.lastImprovementNanos() >= times.firstVisibleNanos()
                        && times.firstReceiptNanos() >= times.firstVisibleNanos()
                        && times.kernelReturnedNanos() == -1 && times.finalReceiptNanos() == -1, "invalid early marks " + times);
                check((times.firstFundedNanos() >= 0) == funded, "conditional classified as funded");
                long paid = b.nodes();
                check(live.poll() == first && live.timing().equals(times)
                        && b.nodes() == paid, "polling mutated the order");
                var duplicate = scheduler.submitProgressive(request, b);
                check(duplicate.poll().status().stop() == FAILED && duplicate.poll().plan() == null, "duplicate admission");
                check(!duplicate.cancel() && live.poll().status().run() == PlanningStatus.Run.RUNNING, "duplicate cancelled its owner");
                if (cancel) {
                    check(live.cancel(), "missed cancellation");
                    var cancelled = live.poll();
                    check(cancelled.status().stop() == CANCELLED && cancelled.plan() == null,
                            "cancelled order delivered an archived plan");
                    try {
                        live.join();
                        throw new AssertionError("cancelled final result");
                    } catch (CancellationException expected) {}
                    check(PlanRetention.sameWitness(request.latest().plan(), first.plan()), "cancellation destroyed historical data");
                }
            } finally {
                release.countDown();
            }
            if (!cancel) {
                var plan = live.join();
                verify(plan, funded);
                var result = live.poll();
                check(result.status().run() == PlanningStatus.Run.FINISHED && result.status().equals(plan.status()) && result.plan() == plan,
                        "final handoff mismatch");
                var times = live.timing();
                check(times.kernelReturnedNanos() >= times.lastImprovementNanos()
                        && times.finalReceiptNanos() >= times.kernelReturnedNanos()
                        && times.firstReceiptNanos() <= times.kernelReturnedNanos()
                        && !live.cancel(), "invalid final marks " + times);
                check(times.equals(request.timing()) && b.reservedBytes() == 0, "lost marks or workspace");
            }
        }
    }

    private static void metadata() {
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        var w = order(b, false);
        try {
            while (!w.advance(null)) {}
            var clock = new PlanningSubmission.Clock();
            var visible = new PlanChannel<String>(5, b, clock);
            var child = new PlanChannel<String>(5, b);
            var p = w.result();
            child.select(p);
            child.forward(visible, PlanChannel.Scope.EXACT);
            var before = clock.snapshot();
            child.proveOriginal();
            visible.select(p.reportedInDomain(p.status(), 100L, 200L));
            check(before.firstVerifiedNanos() >= 0 && visible.latest().status().originalInfeasible()
                    && before.equals(clock.snapshot()), "metadata masqueraded as an improvement");
        } finally {
            w.close();
        }
    }

    private static void secondAttempt() {
        var b = new PlanningBudget(0, 100_000, () -> false);
        b.enableAlgorithmMetrics();
        var w = order(b, true);
        // Exhaust the primary compiler, leaving the independent graph domain runnable.
        b.compilationCharge(b.remainingCompilationWork());
        try (var scheduler = new PlanningScheduler(2, 2, 8, Long.MAX_VALUE)) {
            var live = scheduler.submitProgressive(w, b);
            var plan = live.join();
            verify(plan, true);
            var report = w.algorithms();
            check(w.fallbackMode() && report.fallback() != null, "missing second attempt");
            check(report.primary().changes().stream().noneMatch(change -> change.status().executable()),
                    "recovery attributed to retired account " + report.primary().changes());
            check(report.fallback().changes().stream().anyMatch(change -> change.status().executable()),
                    "lost secondary producer " + report.fallback().changes());
            check(w.algorithms().equals(report), "retired queue still accumulating wait");
        }
    }

    private static void limited() {
        var b = new PlanningBudget(0, 1, () -> false);
        var w = order(b, false);
        try (var scheduler = new PlanningScheduler(1, 2, 2, Long.MAX_VALUE)) {
            var live = scheduler.submitProgressive(w, b);
            try {
                live.join();
                throw new AssertionError("unexpected one-work completion");
            } catch (java.util.concurrent.CompletionException expected) {
                var result = live.poll();
                check(result.status().run() == PlanningStatus.Run.FINISHED && result.status().stop() == PlanningStatus.Stop.SEARCH_LIMIT
                        && result.plan() == null
                        && !result.status().originalInfeasible(), "limit became evidence " + result);
            }
        }
    }

    // A host may submit an already advanced request. Stop its first scheduled
    // visit after a real early witness. A previous timeout in a callback's
    // cause chain cannot authorize the delivery of that witness.
    private static void suspended(Throwable signal, boolean previousLimit) {
        var callback = new AtomicReference<CompletionException>();
        var b = new PlanningBudget(0, 1_000_000, () -> {
            if (callback.get() != null) throw callback.get();
            return false;
        });
        var w = order(b, Map.of("raw", 4L), true);
        while (w.latest().plan() == null || !w.latest().plan().status().executable())
            check(!w.advance(null), "no early witness");
        PlanVerifier.verifyRuntimeInventory(w.latest().plan());
        if (previousLimit) signal.initCause(new PlanningBudget.Exhausted(PlanningStatus.Stop.TIMEOUT));
        callback.set(new CompletionException(signal));
        try (var scheduler = new PlanningScheduler(1, 2, 2, Long.MAX_VALUE)) {
            var live = scheduler.submitProgressive(w, b);
            try {
                live.join();
                throw new AssertionError("delivered after callback failure");
            } catch (CompletionException expected) {
                check(expected == callback.get(), "join changed the original exception");
            }
            var update = live.poll();
            check(update.status().stop() == (signal instanceof CancellationException ? CANCELLED : FAILED) &&
                    update.plan() == null && !update.status().originalInfeasible(),
                    "misclassified callback " + signal + " as " + update.status().stop());
            check(live.timing().finalReceiptNanos() == -1 && b.reservedBytes() == 0,
                    "recorded a delivery or retained a workspace");
        }
    }
}
