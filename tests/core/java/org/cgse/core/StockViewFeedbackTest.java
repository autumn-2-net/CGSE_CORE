// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Final validation feedback must preserve positive-only continuations and their owners. */
public final class StockViewFeedbackTest {
    public static void main(String[] args) throws Exception {
        disabledVariants();
        closedViewsStopWaiting();
        rejectedProposalContinues();
        sameViewChangesSource();
        sameSourcesDifferentExecution();
        validationServiceIsShared();
        productionCutoffIsInconclusive();
        cancellationAndClose();
        candidateMetrics();
        fundedStartupCheck();
        largeCatalogOuterValidation(false, false);
        largeCatalogOuterValidation(true, false);
        largeCatalogOuterValidation(true, true);
        concurrentCandidateMetrics();
        System.out.println("Stock view feedback: retained siblings/source repair, proof cutoff, cancellation and candidate metrics passed");
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static GraphCompiler<String> compiler() {
        return new GraphCompiler<>(List.of(recipe("first", Map.of("ore", 1L), Map.of("C", 1L)),
                recipe("second", Map.of("ore", 1L), Map.of("C", 1L))));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
    }

    private static GraphStockViewPortfolio<String> portfolio(GraphCompiler<String> compiler, PlanningBudget budget) {
        return new GraphStockViewPortfolio<>(compiler, "C", 1, Map.of("ore", 1L), Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.STOCK, budget, System.nanoTime());
    }

    private static void disabledVariants() {
        var blocked = new HashSet<String>();
        blocked.add("graph.stock.support");
        for (var view : GraphStockViewWork.Variant.values()) blocked.add(view.id);
        var empty = budget().disableAlgorithms(blocked);
        check(!GraphStockViewPortfolio.enabled(empty), "Disabled family still enters the service queue");
        try (var work = portfolio(compiler(), empty)) {
            check(work.step() && work.result() == null && !work.confirmedInfeasible(),
                    "Disabling every proposal furnished a conclusion");
            check(empty.nodes() == 0 && empty.reservedBytes() == 0, "Disabled proposal charged the order");
        }
        for (var view : GraphStockViewWork.Variant.values()) {
            if (view.consumer()) continue;
            var disabled = new HashSet<>(blocked);
            disabled.remove(view.id);
            var budget = budget().disableAlgorithms(disabled);
            budget.enableAlgorithmMetrics();
            try (var work = portfolio(compiler(), budget)) {
                while (!work.step()) {}
                var plan = work.result();
                check(plan != null && view.id.equals(budget.sourceOf(plan)), "Orphaned alternative " + view);
                verify(plan, budget);
                work.feedback(CandidateFeedback.ACCEPTED);
            }
            check(budget.reservedBytes() == 0, "Disabled sibling retained workspace");
        }
    }

    private static void closedViewsStopWaiting() {
        for (int steps : new int[]{0, 1, 8, Integer.MAX_VALUE}) {
            var budget = budget();
            budget.enableAlgorithmMetrics();
            try (var work = portfolio(compiler(), budget)) {
                for (int i = 0; i < steps && !work.step(); i++) {}
                if (steps == Integer.MAX_VALUE) {
                    check(work.result() != null, "The portfolio lost its deliverable");
                    verify(work.result(), budget);
                } else budget.cancel();
            }
            var retired = budget.algorithmMetrics();
            check(retired.instances().stream().anyMatch(x -> x.id() != 0), "No tickets in cancellation fixture");
            if (steps == 0) check(retired.instances().stream().noneMatch(x -> x.algorithm().startsWith("graph.stock.")
                    && !x.algorithm().equals("graph.stock.canonical")), "Dormant alternatives accrued queue time");
            check(retired.instances().equals(budget.algorithmMetrics().instances()), "Closed stock views still accrue wait");
            check(budget.reservedBytes() == 0, "Closed stock views retained memory");
        }
    }

    private static void rejectedProposalContinues() {
        var compiler = compiler();
        var budget = budget();
        int rejected = 0;
        try (var work = portfolio(compiler, budget)) {
            for (int steps = 0; steps < 100_000; steps++) {
                if (!work.step()) continue;
                var plan = work.result();
                check(plan != null, "Rejecting one witness exhausted other source views");
                long before = budget.nodes();
                check(work.step() && work.result() == plan && budget.nodes() == before, "Unacknowledged proposal was rerun");
                verify(plan, budget);
                if (plan.patternTimes().containsKey("second")) {
                    check(rejected > 1, "Sibling proposals with identical counts were suppressed");
                    check(budget.reservedBytes() > 0, "Proposal prematurely closed its continuation");
                    work.feedback(CandidateFeedback.ACCEPTED);
                    check(budget.reservedBytes() == 0, "Accepted portfolio leaked reservations");
                    // Local rejection must not invalidate the catalog or its compiler caches.
                    var other = new GraphPlanningWork<>(compiler, "C", 1, Map.of("ore", 1L), false, true, budget);
                    try {
                        while (!other.step()) {}
                        check(other.result().status().executable(), "View-local rejection escaped into a global conflict");
                    } finally { other.close(); }
                    return;
                }
                rejected++;
                check(rejected <= 20, "Rejected view repeated instead of repairing sources");
                work.feedback(CandidateFeedback.INCONCLUSIVE);
            }
            throw new AssertionError("No continuation witness");
        } finally {
            check(budget.reservedBytes() == 0, "Portfolio leaked after final close");
        }
    }

    private static void sameViewChangesSource() {
        var budget = budget();
        try (var work = new GraphStockViewWork<>(compiler(), "C", 1, Map.of("ore", 1L), Set.of(), Map.of(), Set.of(),
                false, true, CatalystPolicy.STOCK, budget, System.nanoTime(), GraphStockViewWork.Variant.CANONICAL, () -> null)) {
            while (!work.step()) {}
            var original = work.result().patternTimes();
            verify(work.result(), budget);
            work.feedback(CandidateFeedback.REJECTED);
            while (!work.step()) {}
            check(work.result() != null && !work.result().patternTimes().equals(original),
                    "View did not replace a rejected source");
            verify(work.result(), budget);
            work.feedback(CandidateFeedback.ACCEPTED);
            try {
                work.feedback(CandidateFeedback.REJECTED);
                throw new AssertionError("Closed view was resurrected");
            } catch (IllegalStateException expected) {}
        }
        check(budget.reservedBytes() == 0, "Source repair leaked reservations");
    }

    private static void productionCutoffIsInconclusive() {
        var first = recipe("seed", Map.of("C", 1L), Map.of("A", 1L));
        var main = recipe("make", Map.of("A", 2L, "B", 3L), Map.of("A", 1L, "C", 3L));
        var plan = new GraphPlan<>("C", 3, false,
                new PlanStep.Sequence(List.of(new PlanStep.Batch("seed", 1), new PlanStep.Batch("make", 1))),
                Map.of("seed", first, "make", main), Map.of("A", 1L, "B", 3L, "C", 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        // One indivisible make already produces the entire order. No smaller
        // output submultiset can preserve its positive gain.
        production(plan, ForceCraftProof.Outcome.PROVED);

        var grow = recipe("grow", Map.of("C", 1L), Map.of("C", 2L));
        var growOnce = new PlanStep.Batch("grow", 1);
        // Two grows gain two. Under the two-output cap only one grow fits.
        production(new GraphPlan<>("C", 3, false, new PlanStep.Sequence(List.of(growOnce, growOnce)),
                Map.of("grow", grow), Map.of("C", 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0),
                ForceCraftProof.Outcome.PROVED);

        // Each make produces one C. Two makes match the required net gain
        // exactly, so the strict ratio bound cannot decide either case.
        var once = new PlanStep.Batch("make", 1);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("seed", 1), once, once, once));
        var catalyst = recipe("make", Map.of("A", 1L, "B", 1L), Map.of("A", 1L, "C", 1L));
        // Without A in stock every productive subsequence must first spend C.
        production(new GraphPlan<>("C", 3, false, word, Map.of("seed", first, "make", catalyst),
                Map.of("B", 3L, "C", 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0),
                ForceCraftProof.Outcome.PROVED);

        var consumable = recipe("make", Map.of("A", 1L, "B", 1L), Map.of("C", 1L));
        var stock = Map.of("A", 2L, "B", 3L, "C", 1L);
        // A physical counterexample: omit the seed and the third make. The
        // resulting word still gains two C and uses exactly two production runs.
        PlanVerifier.verify(new GraphPlan<>("C", 3, false, new PlanStep.Batch("make", 2),
                Map.of("make", consumable), stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0));
        production(new GraphPlan<>("C", 3, false, word, Map.of("seed", first, "make", consumable),
                stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0),
                ForceCraftProof.Outcome.RELAXATION_INCONCLUSIVE);
    }

    private static void production(GraphPlan<String> plan, ForceCraftProof.Outcome expected) {
        var budget = budget();
        try (var verification = new PlanVerification<>(plan, budget)) {
            while (!verification.step()) {}
            var control = budget();
            checkProduction(plan, verification, control, expected);
            long units = control.searchWork();
            check(control.reservedBytes() == 0, "Control leaked");
            var exact = new PlanningBudget(0, units, () -> false);
            checkProduction(plan, verification, exact, expected);
            check(exact.reservedBytes() == 0, "Exact proof leaked");
            if (units > 1) {
                var interrupted = new PlanningBudget(0, units - 1, () -> false);
                try (var proof = new ForceCraftProof<>(plan, verification, Map.of(), interrupted)) {
                    try {
                        while (!proof.step()) {}
                        check(!proof.proved() && proof.feedback() == CandidateFeedback.INCONCLUSIVE,
                                "Incomplete proof reported a conclusion");
                    } catch (PlanningBudget.Exhausted stop) {
                        check(stop.limit() == PlanningStatus.Stop.SEARCH_LIMIT && !proof.proved(), "Wrong proof scope");
                    }
                }
                check(interrupted.reservedBytes() == 0, "Interrupted proof leaked");
            }
        }
        check(budget.reservedBytes() == 0, "Verification leaked");
    }

    private static void checkProduction(GraphPlan<String> plan, PlanVerification<String> verification,
                                        PlanningBudget budget, ForceCraftProof.Outcome expected) {
        try (var proof = new ForceCraftProof<>(plan, verification, Map.of(), budget)) {
            while (!proof.step()) {}
            var feedback = expected == ForceCraftProof.Outcome.PROVED
                    ? CandidateFeedback.ACCEPTED : CandidateFeedback.INCONCLUSIVE;
            check(proof.outcome() == expected && proof.feedback() == feedback,
                    "Expected " + expected + " but got " + proof.outcome() + "/" + proof.feedback());
        }
    }

    private static void sameSourcesDifferentExecution() {
        var recipes = List.of(recipe("seed", Map.of("C", 1L), Map.of("A", 1L)),
                recipe("make", Map.of("A", 2L, "B", 3L), Map.of("A", 1L, "C", 3L)));
        var budget = budget();
        try (var work = new GraphStockViewWork<>(new GraphCompiler<>(recipes), "C", 3, Map.of("A", 1L, "B", 6L, "C", 1L),
                Set.of(), Map.of(), Set.of(), false, true, CatalystPolicy.STOCK, budget, System.nanoTime(), GraphStockViewWork.Variant.CANONICAL, () -> null)) {
            while (!work.step()) {}
            check(work.result() != null, "Missing initial cyclic proposal");
            verify(work.result(), budget);
            work.feedback(CandidateFeedback.INCONCLUSIVE);
            while (!work.step()) {}
            check(work.result() != null, "Rejected witness discarded another execution of the same sources");
            verify(work.result(), budget);
        }
        check(budget.reservedBytes() == 0, "Same-source execution retry leaked");
    }

    private static void validationServiceIsShared() {
        var budget = budget();
        try (var work = portfolio(compiler(), budget)) {
            while (!work.step()) {}
            int origin = work.proposalView();
            // The request has paid the validation. Only the original view gets that service.
            budget.charge(300_000);
            work.feedback(CandidateFeedback.INCONCLUSIVE);
            long charged = budget.nodes();
            work.validationTicks(origin, 300_000L * PlanningBudget.WORK_SCALE);
            check(budget.nodes() == charged, "Validation was charged twice to the request");
            while (!work.step()) {}
            check(work.result() != null && work.proposalView() != origin, "Paid validation starved a sibling");
        }
        check(budget.reservedBytes() == 0, "Validation handoff leaked");
    }

    private static void cancellationAndClose() {
        for (int stop = 0; stop < 100; stop++) {
            var budget = budget();
            var work = portfolio(compiler(), budget);
            for (int step = 0; step < stop && !work.step(); step++) {}
            budget.cancel();
            try {
                if (work.result() == null) work.step();
                else work.feedback(CandidateFeedback.ACCEPTED);
                throw new AssertionError("Cancelled candidate was published");
            } catch (java.util.concurrent.CancellationException expected) {
                // Cancellation during construction or pending validation shares the same owner.
            } finally {
                work.close();
                work.close();
            }
            check(budget.reservedBytes() == 0, "Cancellation/duplicate close leaked at step " + stop);
        }
    }

    private static void candidateMetrics() {
        for (boolean enabled : new boolean[] { false, true }) {
            var budget = budget();
            if (enabled) budget.enableMetrics();
            var work = new GraphPlanningWork<>(compiler(), "C", 1, Map.of("ore", 1L), false, true, budget);
            try {
                while (!work.step()) {}
                check(work.result().status().executable(), "Metrics changed solve behavior");
            } finally { work.close(); }
            var metrics = budget.candidates();
            if (enabled) {
                var counts = metrics.origins().get(PlanningBudget.CandidateOrigin.SOURCE_GRAPH);
                check(counts != null && counts.proposed() == 1 && counts.accepted() == 1 && counts.abandoned() == 0,
                        "Candidate was not settled exactly once");
                check(counts.validationWork() > 0 && counts.validationNanos() > 0 && metrics.firstVerifiedSearchWork() > 0 &&
                        metrics.firstVerifiedCompilationWork() > 0 && metrics.firstVerifiedElapsedNanos() >= 0, "Missing verified-work observation");
            } else check(metrics.origins().isEmpty() && metrics.firstVerifiedSearchWork() == -1, "Disabled telemetry retained candidates");
            if (enabled) PlanningCostTraceTest.conserved(budget);
            check(budget.reservedBytes() == 0, "Metrics test leaked");
        }
    }

    private static void fundedStartupCheck() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        recipes.add(recipe("spend", Map.of("A", 3L), Map.of("T", 1L)));
        recipes.add(recipe("retain", Map.of("A", 1L, "B", 1L), Map.of("T", 1L)));
        recipes.add(recipe("grow", Map.of("A", 1L, "ore", 1L), Map.of("A", 2L)));
        for (int i = 0; i < 4096; i++)
            recipes.add(recipe("unrelated" + i, Map.of("ore" + i, 1L), Map.of("part" + i, 1L)));

        // Both stocks cover the first word. With only three A, it would
        // exhaust the only possible starter for every future A production.
        // Use a cold catalog for each order so each owes the full check.
        for (long held : new long[] {4, 3}) {
            var budget = new PlanningBudget(0, 131_072, 64L << 20, () -> false, System::nanoTime);
            var stock = Map.of("A", held, "B", 1L);
            try (var views = new GraphStockViewPortfolio<>(new GraphCompiler<>(recipes), "T", 1, stock,
                    Set.of(), Map.of(), Set.of(), true, true, CatalystPolicy.MINIMAL, budget, 0)) {
                while (!views.step()) {}
                var plan = views.result();
                check(plan != null && plan.status().executable(), "No funded candidate before the request limit");
                verify(plan, budget);
                PlanVerifier.verifyRuntimeInventory(plan);
                for (var need : plan.initialExact().entrySet())
                    check(need.getValue().compareTo(BigInteger.valueOf(stock.getOrDefault(need.getKey(), 0L))) <= 0,
                            "Candidate exceeded original stock");
                var counts = plan.patternTimesExact();
                var spent = counts.getOrDefault("spend", BigInteger.ZERO);
                var retained = counts.getOrDefault("retain", BigInteger.ZERO);
                check(spent.add(retained).equals(BigInteger.ONE) &&
                        spent.multiply(BigInteger.valueOf(3)).add(retained).compareTo(BigInteger.valueOf(held)) < 0,
                        "Lost the startup reserve");
            }
            check(budget.reservedBytes() == 0, "Startup check leaked memory");
        }
    }

    private static void largeCatalogOuterValidation(boolean pressure, boolean inject) {
        List<GraphRecipe<String>> recipes = new ArrayList<>();
        // A large source domain and a separate frame obligation must survive
        // outer validation no matter which producer supplies the proposal.
        recipes.add(recipe("goal", Map.of("X", 10L, "frame", 1L), Map.of("C", 1L)));
        for (int i = 0; i < 8200; i++) recipes.add(recipe("unfunded" + i, Map.of("absent" + i, 1L), Map.of("X", 1L)));
        if (pressure) {
            recipes.add(2, recipe("funded", Map.of("Y", 1L), Map.of("X", 2L)));
            recipes.add(3, recipe("activate", Map.of("X", 1L, "ore", 1L), Map.of("Y", 1L)));
        } else recipes.add(2, recipe("funded", Map.of("ore", 1L), Map.of("X", 10L)));
        // A positive net target fold can now finish verification with no
        // allocation. Exercise it with zero spare bytes, then separately
        // force an over-limit request at the next validation checkpoint.
        var failure = new PlanningBudget[1];
        var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> {
            if (failure[0] != null) {
                var owner = failure[0];
                failure[0] = null;
                owner.reserve(owner.availableBytes() + 1);
                throw new AssertionError("Accepted excess validation memory");
            }
            return false;
        }, System::nanoTime);
        budget.enableMetrics();
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "C", 1, Map.of("X", 1L, "ore", 20L, "frame", 1L), false, true, budget);
        long occupied = 0;
        try {
            while (!work.step()) {
                if (pressure && occupied == 0 && budget.candidates().origins().values().stream()
                        .anyMatch(c -> c.proposed() > c.accepted() + c.rejected() + c.inconclusive() + c.abandoned() + c.invalid())) {
                    occupied = budget.availableBytes();
                    budget.reserve(occupied);
                    if (inject) failure[0] = budget;
                }
            }
            if (pressure) check(occupied > 0 && failure[0] == null, "Missed the pressure boundary");
            budget.release(occupied);
            occupied = 0;
            check(work.result().status().executable(), "Stock continuation failed outside full-count admission: " + budget.diagnostics());
            verify(work.result(), budget);
            var counts = budget.candidates().origins().values();
            check(counts.stream().mapToLong(PlanningBudget.CandidateCounts::accepted).sum() == 1 &&
                    counts.stream().allMatch(c -> c.proposed() == c.accepted() + c.rejected() + c.inconclusive()),
                    "Validation lost a proposal " + budget.candidates());
            check(budget.failureDetail().isEmpty(), "Recovered optional-memory failure left a terminal cause");
        } finally { work.close(); budget.release(occupied); }
        check(budget.reservedBytes() == 0, "Large stock-view validation leaked");
        PlanningCostTraceTest.conserved(budget);
        var stages = budget.pipelineMetrics().costs();
        for (var e : budget.candidates().origins().entrySet()) if (e.getValue().accepted() > 0) {
            var origin = PlanningCostTrace.Origin.valueOf(e.getKey().name());
            check(stages.entrySet().stream().anyMatch(cost -> cost.getKey().origin() == origin &&
                    cost.getKey().stage() == PlanningCostTrace.Stage.VERIFY && cost.getValue().searchTicks() >= 0 &&
                    (cost.getValue().searchTicks() > 0 || inject && e.getValue().validationWork() == 0)),
                    "Verification accounting lost origin " + origin);
        }
    }

    private static void verify(GraphPlan<String> plan, PlanningBudget budget) {
        try (var verification = new PlanVerification<>(plan, budget)) {
            while (!verification.step()) {}
            try (var production = new ForceCraftProof<>(plan, verification, Map.of(), budget)) {
                while (!production.step()) {}
                check(production.proved(), "Source proposal did not satisfy physical production");
            }
        }
    }

    private static void concurrentCandidateMetrics() throws Exception {
        var budget = budget();
        budget.enableMetrics();
        var compiler = compiler();
        var pool = java.util.concurrent.Executors.newFixedThreadPool(4);
        try {
            List<java.util.concurrent.Callable<Boolean>> jobs = new ArrayList<>();
            for (int i = 0; i < 32; i++) jobs.add(() -> {
                var work = new GraphPlanningWork<>(compiler, "C", 1, Map.of("ore", 1L), false, true, budget);
                try {
                    while (!work.step()) {}
                    return work.result().status().executable();
                } finally { work.close(); }
            });
            for (var future : pool.invokeAll(jobs)) check(future.get(), "Concurrent request failed");
        } finally { pool.shutdownNow(); }
        var counts = budget.candidates().origins().get(PlanningBudget.CandidateOrigin.SOURCE_GRAPH);
        check(counts.proposed() == 32 && counts.accepted() == 32 && counts.abandoned() == 0,
                "Parallel candidate settlements were lost/doubled: " + counts);
        check(budget.reservedBytes() == 0, "Concurrent candidate verification leaked");
        PlanningCostTraceTest.conserved(budget);
    }

    private static void check(boolean value, String reason) {
        if (!value) throw new AssertionError(reason);
    }
}
