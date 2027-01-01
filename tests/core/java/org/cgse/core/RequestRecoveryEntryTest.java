package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

/** Independent budgets and the real scheduled FULL -> ACYCLIC handoff. */
public final class RequestRecoveryEntryTest {
    private static int checks;
    private static final long WORK = 1_000_000, BYTES = 32L << 20;

    public static void main(String[] args) throws Exception {
        budgetIdentity();
        reviewAfterRecovery();
        for (int workers : new int[]{1, 4}) {
            for (String cause : List.of("work", "compilation", "time", "memory", "graph"))
                transition(cause, workers);
            stopsOnResult(workers);
            unknownTarget(workers);
            ordinaryRecoveryDoesNotInferSeeds(workers);
        }
        failedRecovery();
        System.out.println("RequestRecoveryEntryTest: " + checks + " checks");
    }

    private static void budgetIdentity() {
        var clock = new AtomicLong();
        var old = new PlanningBudget(20, 100, 80, 0, 4096, () -> false, clock::get);
        old.start(); clock.set(20_000_000L); old.cancel();
        var next = old.independentSolve(() -> false);
        next.charge(1);
        check(next.searchWork() == 1 && next.compilationWork() == 0, "Fresh counters");
        clock.addAndGet(19_000_000L); next.charge(1);
        clock.addAndGet(1_000_000L);
        expectLimit(next::checkpoint, PlanningStatus.Stop.TIMEOUT);
        var work = old.independentSolve(() -> false);
        for (int i = 0; i < 100; i++) work.charge(1);
        expectLimit(() -> work.charge(1), PlanningStatus.Stop.SEARCH_LIMIT);
        var compilation = old.independentSolve(() -> false);
        for (int i = 0; i < 80; i++) compilation.compilationCharge(1);
        expectLimit(() -> compilation.compilationCharge(1), PlanningStatus.Stop.SEARCH_LIMIT);
        var memory = old.independentSolve(() -> false);
        memory.reserve(4096);
        expectLimit(() -> memory.reserve(1), PlanningStatus.Stop.MEMORY_LIMIT);
        memory.release(4096);
        try { old.independentSolve(() -> true).charge(1); throw new AssertionError("Player cancellation lost"); }
        catch (CancellationException expected) { checks++; }
    }

    /** The host owns the completed request until its source review finishes. */
    private static void reviewAfterRecovery() {
        for (boolean limited : List.of(true, false)) for (boolean cancel : List.of(false, true)) {
            var stop = new java.util.concurrent.atomic.AtomicBoolean();
            var budget = new PlanningBudget(0, WORK, WORK, 8192, BYTES, stop::get, System::nanoTime);
            budget.enableMetrics();
            var request = new RequestPlanningWork<>(new GraphCompiler<>(chain(1)), "k1", 1, Map.of(), Set.of(), null,
                    true, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, budget, stop::get, ignored -> {});
            PlanningBudget review;
            try {
            if (limited) {
                budget.compilationCharge(WORK);
                while (request.activeBudget() == budget) check(!request.advance(null), "missing recovery attempt");
                while (request.latest().plan() == null) {
                    boolean done = request.advance(null);
                    check(!done || request.latest().plan() != null, "no checked recovery bill");
                }
            }
                var plan = request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                check(request.fallbackMode() && !plan.missingExact().isEmpty(), "Expected a restricted supply preview");
                review = request.activeBudget();
                check(review != budget && review.searchWork() > 0, "Preview lost its actual account");
                long before = request.costs().totalCompilationWork();
                review.compilationCharge(1);
                check(request.costs().totalCompilationWork() == before + 1, "Source review missing from compilation work");
                if (cancel) {
                    stop.set(true);
                    expectCancelled(review);
                }
            } finally {
                request.close();
            }
            expectCancelled(review);
        }
    }

    private static void expectCancelled(PlanningBudget account) {
        try { account.checkpoint(); throw new AssertionError("Closed or cancelled account still active"); }
        catch (CancellationException expected) { checks++; }
    }

    private static void transition(String cause, int workers) throws Exception {
        var clock = new AtomicLong();
        var budget = new PlanningBudget(cause.equals("time") ? 20 : 0, WORK, BYTES, () -> false, clock::get);
        budget.enableMetrics();
        var request = request(chain(540), "k540", budget);
        if (cause.equals("work")) budget.charge(WORK);
        if (cause.equals("compilation")) budget.compilationCharge(WORK);
        if (cause.equals("time")) { budget.start(); clock.set(20_000_000L); }
        var memory = cause.equals("memory");
        if (memory) budget.reserve(BYTES);
        try (var scheduler = new PlanningScheduler(workers, 4, 32, 1_000_000L)) {
            var plan = scheduler.submit(new PlanningScheduler.Work<GraphPlan<String>>() {
                boolean held = memory;

                public boolean advance(PlanningScheduler.Slice slice) {
                    if (cause.equals("graph")) throw new PlanningBudget.Exhausted(PlanningStatus.Stop.GRAPH_LIMIT);
                    try { return request.advance(slice); }
                    finally { if (request.activeBudget() != budget) release(); }
                }

                public GraphPlan<String> result() { return request.result(); }
                public GraphPlan<String> limited(PlanningBudget.Exhausted stop) { return request.limited(stop); }
                public PlanningBudget activeBudget() { return request.activeBudget(); }
                public CompletableFuture<?> waitingFor() { return request.waitingFor(); }
                public void close() { release(); request.close(); }

                private void release() {
                    if (held) {
                        held = false;
                        budget.release(BYTES);
                    }
                }
            }, budget).get(45, TimeUnit.SECONDS);
            check(plan.status().executable() && plan.patternTimes().size() == 540, cause + ": fresh solve failed");
            PlanVerifier.verify(plan);
            check(request.fallbackMode(), cause + ": no ACYCLIC result");
        }
        var second = request.activeBudget();
        check(second != budget && second.searchWork() > 0 && second.compilationWork() > 0, cause + ": no second account");
        check(second.searchWork() <= WORK && second.compilationWork() <= WORK, cause + ": wrong caps");
        check(budget.reservedBytes() == 0 && second.reservedBytes() == 0, cause + ": leaked memory");
        var expected = switch (cause) {
            case "memory" -> PlanningStatus.Stop.MEMORY_LIMIT;
            case "graph" -> PlanningStatus.Stop.GRAPH_LIMIT;
            case "time" -> PlanningStatus.Stop.TIMEOUT;
            default -> PlanningStatus.Stop.SEARCH_LIMIT;
        };
        check(request.attempts().primary().status().stop() == expected &&
                request.attempts().fallback().mode() == GraphMode.ACYCLIC, "wrong handoff " + request.attempts());
    }

    private static void unknownTarget(int workers) throws Exception {
        var budget = new PlanningBudget(0, WORK, BYTES, () -> false, System::nanoTime);
        var work = request(chain(1), "absent", budget);
        try (var scheduler = new PlanningScheduler(workers, 4, 32, 1_000_000)) {
            try {
                scheduler.submit(work, budget).get(10, TimeUnit.SECONDS);
                throw new AssertionError("no pattern produced the requested target");
            } catch (ExecutionException stopped) {
                check(PlanningFailure.status(stopped).unresolved() &&
                        work.attempts().fallback() != null && !work.latest().status().originalInfeasible(), "unknown " + work.attempts());
            }
        }
        check(work.activeBudget().reservedBytes() == 0 && budget.reservedBytes() == 0, "No-pattern leak");
    }

    private static void stopsOnResult(int workers) throws Exception {
        var b = new PlanningBudget(0, WORK, () -> false);
        var request = new RequestPlanningWork<>(new GraphCompiler<>(chain(1)), "k1", 1, Map.of(), Set.of(), null,
                false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, b, () -> false,
                ignored -> { throw new AssertionError("verified full bill entered recovery"); });
        try (var scheduler = new PlanningScheduler(workers, 4, 32, 1_000_000)) {
            var paid = scheduler.submit(request, b).get(10, TimeUnit.SECONDS);
            check(paid.missing().equals(Map.of("k0", 1L)) && paid.patternTimes().equals(Map.of("r0", 1L)),
                    "Expected exact shortage");
            PlanVerifier.verify(paid.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(paid.fundedForVerification());
        }
        check(b.reservedBytes() == 0 && request.activeBudget() == b && request.latest().status().originalInfeasible() &&
                request.attempts().fallback() == null, "Valid preview or proof started a second solve");
    }

    private static void failedRecovery() throws Exception {
        var b = new PlanningBudget(0, 1, 1, () -> false, System::nanoTime);
        var r = request(chain(1), "k1", b);
        try (var scheduler = new PlanningScheduler(1, 4, 32, 1_000_000)) {
            try { scheduler.submit(r, b).get(10, TimeUnit.SECONDS); throw new AssertionError("Invented plan"); }
            catch (ExecutionException expected) {
                check(expected.getCause() instanceof PlanningBudget.Exhausted, "Lost original limit or null-work crash: " + expected.getCause());
            }
        }
        check(r.activeBudget() != b && r.attempts().fallback() != null, "Limit did not start recovery");
    }

    private static void ordinaryRecoveryDoesNotInferSeeds(int workers) throws Exception {
        var recipes = List.of(
                new GraphRecipe<>("grow", "grow", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("A", 2L)),
                new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("T", 1L)));
        for (var policy : List.of(CatalystPolicy.MINIMAL, CatalystPolicy.STOCK, new CatalystPolicy(16, 8))) {
            for (boolean explicitReserve : new boolean[]{false, true}) {
                var budget = new PlanningBudget(0, WORK, BYTES, () -> false, System::nanoTime);
                var checkpoint = explicitReserve
                        ? new GraphJobRuntime.ReplanCheckpoint<>(1, "T", 1, Map.of("A", 1L), Map.<String, Long>of())
                        : null;
                var request = new RequestPlanningWork<>(new GraphCompiler<>(recipes), "T", 1, Map.of("A", 1L), Set.of(),
                        checkpoint, true, false, "REPORT_MISSING_ITEMS", policy, true, false, budget, () -> false,
                        ignored -> {});
                budget.charge(WORK);
                GraphPlan<String> plan;
                try (var scheduler = new PlanningScheduler(workers, 4, 32, 1_000_000)) {
                    plan = scheduler.submit(request, budget).get(15, TimeUnit.SECONDS);
                }
                check(request.fallbackMode(), "Exhausted FULL did not enter ordinary recovery");
                check(plan.patternTimes().equals(Map.of("finish", 1L)), "Recovery used a growth recipe");
                check(plan.seeds().equals(explicitReserve ? Map.of("A", 1L) : Map.of()),
                        "Recovery inferred a seed or lost an explicit final reserve");
                check(plan.missing().equals(explicitReserve ? Map.of("A", 1L) : Map.of()),
                        "Ordinary material requirements changed");
                check(plan.status().executable() != explicitReserve, "Ordinary reserve bill became executable");
                PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(),
                        plan.recipes(), plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
                var second = request.activeBudget();
                check(second != budget && request.attempts().fallback().mode() == GraphMode.ACYCLIC, "Recovery used wrong graph mode");
                check(budget.reservedBytes() == 0 && second.reservedBytes() == 0, "Ordinary recovery leaked workspace");
            }
        }
    }

    private static RequestPlanningWork<String> request(List<GraphRecipe<String>> recipes, String target, PlanningBudget budget) {
        return new RequestPlanningWork<>(new GraphCompiler<>(recipes), target, 1, Map.of("k0", 1L), Set.of(), null,
                false, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, budget, () -> false, ignored -> {});
    }
    private static List<GraphRecipe<String>> chain(int count) {
        var result = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < count; i++) result.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("k" + i, 1)), Map.of("k" + (i + 1), 1L)));
        return result;
    }
    private static void expectLimit(Runnable action, PlanningStatus.Stop expected) {
        try { action.run(); throw new AssertionError("Expected " + expected); }
        catch (PlanningBudget.Exhausted e) { check(e.limit() == expected, "Wrong limit " + e.limit()); }
    }
    private static void check(boolean value, String why) { checks++; if (!value) throw new AssertionError(why); }
}
