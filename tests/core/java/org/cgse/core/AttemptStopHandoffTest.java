// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Retirement of FULL must not cancel the independently validated ACYCLIC result. */
public final class AttemptStopHandoffTest {
    private static void await(CountDownLatch event) {
        try {
            if (!event.await(5, TimeUnit.SECONDS)) throw new AssertionError("missing worker synchronization");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new AssertionError(interrupted);
        }
    }

    private static void check(GraphPlan<String> plan, boolean bill) {
        if (plan == null || !plan.patternTimes().equals(Map.of("make", 1L)) ||
                plan.status().executable() == bill || plan.status().conditionalPreview() != bill ||
                !plan.missing().equals(bill ? Map.of("raw", 1L) : Map.of()))
            throw new AssertionError("missing restricted receipt: " + (plan == null ? null : plan.status()));
        PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(),
                plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
    }

    private static void run(String mode) throws Exception {
        boolean bill = mode.endsWith("Bill");
        boolean parallel = mode.startsWith("worker");
        boolean asynchronous = mode.startsWith("resume");
        boolean user = mode.equals("user");
        boolean control = mode.startsWith("control");
        boolean steal = mode.startsWith("steal");
        var clock = new AtomicLong();
        var pool = new PlanningMemory(32L << 20);
        var b = new PlanningBudget(1, 1_000_000, 1_000_000, 8192, 32L << 20,
                () -> false, clock::get).memory(pool);
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("target", 1L));
        var compiler = new GraphCompiler<>(List.of(recipe));
        var request = new RequestPlanningWork<>(compiler, "target", 1, bill ? Map.of() : Map.of("raw", 1L),
                Set.of(), null, false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true,
                false, b, () -> false, ignored -> {});
        var active = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var closes = new AtomicInteger();
        var calls = new AtomicInteger();
        var error = new LinkageError("physical worker failure");
        var cancelled = new CancellationException("independent worker cancellation");
        var host = new PlanningScheduler.Work<GraphPlan<String>>() {
            CompletableFuture<?> old;
            boolean launched;
            public PlanningBudget activeBudget() { return request.activeBudget(); }
            public boolean advance(PlanningScheduler.Slice slice) {
                if (launched) return request.advance(slice);
                launched = true;
                b.start();
                Supplier<Integer> optional = () -> {
                    calls.incrementAndGet();
                    b.reserve(32);
                    try {
                        active.countDown();
                        await(release);
                        if (mode.equals("workerError")) throw error;
                        if (mode.equals("workerCancel")) throw cancelled;
                        if (mode.equals("workerLimit")) throw new PlanningBudget.Exhausted();
                        b.checkpoint();
                        return 1;
                    } finally { b.release(32); }
                };
                if (!control) old = steal ? slice.forkStealing(PlanningBudget.Phase.SOLVE, List.of(optional, optional))
                                          : slice.fork(List.of(optional));
                try {
                    if (parallel) await(active);
                    if (asynchronous) {
                        clock.set(1_000_000);
                        if (request.advance(slice) || request.activeBudget() == b)
                            throw new AssertionError("expected an actual scheduled switch");
                        return false;
                    }
                    var answer = request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                    check(answer, bill);
                    if (user) b.cancel();
                    return true;
                } finally { release.countDown(); }
            }
            public CompletableFuture<?> waitingFor() {
                if (old != null && !old.isDone()) return old;
                return request.waitingFor();
            }
            public GraphPlan<String> result() { return request.result(); }
            public void close() {
                if (old != null && !old.isDone()) throw new AssertionError("unsettled old batch");
                closes.incrementAndGet();
                request.close();
            }
        };
        GraphPlan<String> received = null;
        Throwable outcome = null;
        try (var scheduler = new PlanningScheduler(parallel ? 2 : 1, 1, 32, 10_000_000)) {
            try { received = scheduler.submit(host, b).get(8, TimeUnit.SECONDS); }
            catch (CancellationException | ExecutionException failure) { outcome = PlanRetention.cause(failure); }
            if (scheduler.pendingRequests() != 0) throw new AssertionError("admission held");
        } finally { release.countDown(); }
        var saved = request.result();
        check(saved, bill);
        var attempts = request.attempts();
        System.out.println(mode + " calls=" + calls + " closed=" + closes + " saved=" + saved.status() +
                " rootCancelled=" + b.explicitlyCancelled() + " delivered=" + outcome +
                " first=" + attempts.primary() + " next=" + attempts.fallback());
        if (request.activeBudget() == b || !request.fallbackMode() || attempts.primary().status().originalInfeasible() ||
                attempts.fallback().status().originalInfeasible() || attempts.fallback().mode() != GraphMode.ACYCLIC ||
                attempts.primary().status().stop() != (asynchronous ? PlanningStatus.Stop.TIMEOUT : PlanningStatus.Stop.SEARCH_LIMIT) ||
                calls.get() != (parallel ? 1 : 0) || closes.get() != 1 || b.reservedBytes() != 0 ||
                request.activeBudget().reservedBytes() != 0 || pool.used() != 0 || compiler.cacheMetrics().activeSearches() != 0)
            throw new AssertionError("wrong scope, execution or ownership");
        if (mode.equals("workerCancel") ? outcome != cancelled :
                mode.equals("workerError") ? outcome != error :
                user ? !(outcome instanceof CancellationException) :
                outcome != null || received != saved || b.explicitlyCancelled())
            throw new AssertionError("wrong public result", outcome);
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0)
            args = "control controlBill fork steal forkBill resume resumeBill worker workerBill workerLimit workerCancel workerError user".split(" ");
        for (String mode : args) run(mode);
    }
}
