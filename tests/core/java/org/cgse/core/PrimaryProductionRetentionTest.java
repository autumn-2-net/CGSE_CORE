// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Verified internal producers survive the coordinator's repeated validation boundary. */
public final class PrimaryProductionRetentionTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static PlanningBudget.Exhausted exhaust(PlanningBudget budget) {
        try { budget.charge(budget.remainingWork() + 1); }
        catch (PlanningBudget.Exhausted limit) { return limit; }
        throw new AssertionError("budget not exhausted");
    }
    private static GraphRecipe<String> route(String key) {
        return new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, 1)), Map.of("T", 1L));
    }

    private static void incumbentBoundary(GraphMode mode, boolean preserve) {
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(
                new GraphRecipe<>("craft", "craft", List.of(new GraphRecipe.Slot<>("raw", 1),
                        new GraphRecipe.Slot<>("blank", 1)), Map.of("goal", 1L)),
                new GraphRecipe<>("alt", "alt", List.of(new GraphRecipe.Slot<>("raw2", 1)), Map.of("goal", 1L))));
        var stock = Map.of("raw", 1L, "seed", 1L, "raw2", 1L, "blank", 1L);
        var seeds = preserve ? Map.of("seed", 1L) : Map.<String, Long>of();
        var work = new GraphPlanningWork<>(compiler, "goal", 2, stock, Set.of(), seeds, preserve, true, budget, mode);
        try {
            boolean done = false;
            while (!done && (work.latest().plan() == null || !work.latest().plan().status().executable())) done = work.step();
            var receipt = work.latest().plan();
            check(receipt != null && receipt.status().executable(), "producer failed to publish a real two-source witness");
            var limit = exhaust(budget);
            long consumed = budget.nodes();
            for (int export = 0; export < 2; export++) {
                var retained = work.limited(limit);
                check(retained.status().executable() && retained.missingExact().isEmpty(), "verified incumbent lost at limit");
                check(retained.patternTimes().equals(Map.of("craft", 1L, "alt", 1L)) &&
                        retained.steps().equals(receipt.steps()) && retained.recipes().equals(receipt.recipes()), "two-source witness changed");
                check(retained.preserveSeeds() == preserve && retained.seeds().equals(seeds), "seed scope lost");
                check(mode == GraphMode.FULL || retained.status().plan() == PlanningStatus.Plan.FUNDED,
                        "restricted incumbent retained full proof scope");
                PlanVerifier.verify(retained);
                PlanVerifier.verifyRuntimeInventory(retained);
                check(budget.nodes() == consumed, "harvesting restarted production search");
            }
        } finally { work.close(); }
        check(budget.reservedBytes() == 0, "incumbent boundary leaked workspace");
    }
    private static final Map<String, Long> SEEDS = Map.of("seed", 1L);

    private static void verifyBill(GraphPlan<String> plan, int alternatives) {
        check(plan != null && plan.alternatives().size() == alternatives, "Lost accepted prefix");
        var bills = new java.util.HashSet<String>();
        var payments = new java.util.ArrayList<>(plan.alternatives());
        payments.add(plan);
        for (var payment : payments) {
            check(payment.status().conditionalPreview() && payment.preserveSeeds() && payment.seeds().equals(SEEDS),
                    "Invalid domain or seed evidence");
            String input = payment.missing().keySet().iterator().next();
            check(Set.of("raw", "other").contains(input) && bills.add(input), "Repeated or invalid payment");
            check(payment.initial().equals(Map.of("seed", 1L, input, 1L)) && payment.missing().equals(Map.of(input, 1L))
                    && payment.patternTimes().equals(Map.of(input, 1L)), "Invalid recipe or funding");
            PlanVerifier.verify(payment.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(payment.fundedForVerification());
        }
    }

    private static void alternativeBoundary(int stopAfter) {
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(route("raw"), route("other")), GraphMode.ACYCLIC, null);
        var work = new GraphPlanningWork<>(compiler, "T", 1, SEEDS, Set.of(), SEEDS, true, true, budget);
        try {
            boolean done;
            do {
                done = work.step();
                var head = work.latest();
                check(!head.status().originalInfeasible(), "Restricted domain exported a proof");
                if (head.plan() == null) continue;
                int size = head.plan().alternatives().size();
                verifyBill(head.plan(), size);
                if (size == stopAfter) {
                    if (!done) {
                        try { work.result(); throw new AssertionError("Unfinished alternative archive was final"); }
                        catch (IllegalStateException expected) {}
                    }
                    var stop = exhaust(budget);
                    long mark = budget.nodes();
                    verifyBill(work.limited(stop), size);
                    verifyBill(work.limited(stop), size);
                    check(budget.nodes() == mark, "Harvest restarted production verification");
                    return;
                }
            } while (!done);
            verifyBill(work.result(), 1);
            check(stopAfter < 0, "No handoff at requested review boundary");
        } finally {
            work.close();
            check(budget.reservedBytes() == 0, "Alternative validation retained workspace");
        }
    }

    private static GraphPlan<String> bill(GraphRecipe<String> recipe, String paid, boolean preserve, Map<String, Long> seeds) {
        var initial = new java.util.HashMap<>(seeds);
        initial.put(paid, 1L);
        return new GraphPlan<>("T", 1, preserve, new PlanStep.Batch(recipe.id(), 1), Map.of(recipe.id(), recipe),
                initial, seeds, Map.of(paid, 1L), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
    }

    private static void invalidOptions() {
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        var main = route("raw"); var other = route("other"); var bad = route("bad");
        var compiler = new GraphCompiler<>(List.of(main, other, bad), GraphMode.ACYCLIC, null);
        var retained = bill(main, "raw", true, SEEDS);
        verifyBill(retained, 0);
        var targetSupply = new GraphPlan<>("T", 1, true, new PlanStep.Sequence(List.of()), Map.<String, GraphRecipe<String>>of(),
                Map.of("T", 1L, "seed", 1L), SEEDS, Map.of("T", 1L), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        var proposed = targetSupply.withAlternatives(List.of(
                bill(bad, "bad", false, SEEDS), bill(bad, "bad", true, Map.of()),
                bill(bad, "unfunded", true, SEEDS), bill(other, "other", true, SEEDS)));
        try (var review = new RefillPublication<>(retained, proposed, budget)) {
            review.review(new RefillWitnessCheck<>(compiler, SEEDS, Set.of(), SEEDS, Set.of(), true, budget), p -> false);
            do {
                var paid = review.result();
                verifyBill(paid, paid.alternatives().size());
            } while (!review.step());
            verifyBill(review.result(), 1);
        }
        check(budget.reservedBytes() == 0, "Invalid option validation leaked");
    }

    private static void primaryProofInterrupted() {
        int visits = 0;
        for (boolean interrupt : List.of(false, true)) {
            var compiler = new GraphCompiler<>(List.of(route("raw")), GraphMode.ACYCLIC, null);
            var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
            var work = new GraphPlanningWork<>(compiler, "T", 1, Map.of("raw", 1L), true, true, budget);
            try {
                if (!interrupt) {
                    while (work.latest().plan() == null) {
                        if (work.step()) break;
                        if (work.latest().plan() == null) visits++;
                    }
                    check(visits > 0 && work.latest().plan() != null && work.latest().plan().status().executable(), "No physical control");
                    PlanVerifier.verify(work.latest().plan());
                } else {
                    for (int i = 0; i < visits; i++) check(!work.step(), "Evidence changed before verification");
                    check(work.latest().revision() == 0, "Unchecked production published");
                    var answer = work.limited(exhaust(budget));
                    check((answer.status().model() == PlanningStatus.Model.INCOMPLETE || answer.status().stop() == PlanningStatus.Stop.SEARCH_LIMIT)
                            && answer.missingExact().isEmpty()
                            && answer.patternTimes().isEmpty() && !work.latest().status().originalInfeasible(), "Interrupted proof became conclusive");
                }
            } finally { work.close(); }
            check(budget.reservedBytes() == 0, "Interrupted production retained workspace");
        }
    }

    public static void main(String[] args) {
        for (var mode : GraphMode.values()) {
            incumbentBoundary(mode, true);
            incumbentBoundary(mode, false);
        }
        for (int stopAfter : new int[]{0, 1, -1}) alternativeBoundary(stopAfter);
        invalidOptions();
        primaryProofInterrupted();
        System.out.println("PrimaryProductionRetentionTest passed");
    }
}
