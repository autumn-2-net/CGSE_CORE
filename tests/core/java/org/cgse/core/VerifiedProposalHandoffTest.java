// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A completed internal witness survives transfer to repeated final verification. */
public final class VerifiedProposalHandoffTest {
    private static int checks;

    public static void main(String[] args) {
        for (boolean preserve : List.of(false, true)) {
            var stock = Map.of("raw", 1L, "seed", 1L);
            var seeds = preserve ? Map.of("seed", 1L) : Map.<String, Long>of();
            for (var producer : List.of("integer", "allocation", "demand", "cyclic", "paired")) {
                var compiler = new GraphCompiler<>(List.of(recipe()));
                var budget = budget();
                var found = produce(producer, compiler, stock, seeds, preserve, budget);
                check(found != null && found.status().executable(), "No verified production word: " + producer);
                execute(found, stock);
                check(budget.reservedBytes() == 0, "Producer retained workspace: " + producer);
                var owner = new GraphPlanningWork<>(compiler, "goal", 1, stock, Set.of(), seeds, preserve, true, budget)
                        .reuseCandidate(found);
                try {
                    check(owner.latest().plan() == null, "Proposal published before owner verification");
                    while (owner.latest().plan() == null && !owner.step()) {}
                    var paid = owner.latest().plan();
                    check(paid != null && paid.steps() == found.steps(), "Different candidate transferred");
                    retain(owner, budget, paid, stock);
                    budget.cancel();
                    try { owner.step(); throw new AssertionError("Verified incumbent bypassed cancellation"); }
                    catch (java.util.concurrent.CancellationException expected) { checks++; }
                } finally { owner.close(); }
                check(budget.reservedBytes() == 0, "Handoff retained workspace: " + producer);
            }
        }
        ordinaryProposalsStayUnverified();
        missingCountsStayMissing();
        System.out.println("VerifiedProposalHandoffTest PASS: checks=" + checks);
    }

    private static GraphPlan<String> produce(String producer, GraphCompiler<String> compiler,
                                             Map<String, Long> stock, Map<String, Long> seeds,
                                             boolean preserve, PlanningBudget budget) {
        long now = System.nanoTime();
        switch (producer) {
            case "integer" -> {
                var order = new PlanChannel<String>(1);
                try (var search = new IntegerCountSearch<>(compiler, "goal", 1, stock, seeds, Set.of(), Set.of(),
                        preserve, true, budget, now)) {
                    search.forward(order, PlanChannel.Scope.EXACT);
                    while (!search.step()) {}
                    check(search.confirmedPlan() == order.latest().plan(), "Count receipt was lost on handoff");
                    return search.result();
                }
            }
            case "allocation" -> {
                var search = new AllocationSearch<>(compiler, "goal", 1, stock, Set.of(), seeds,
                        preserve, true, Set.of(), budget, now);
                try {
                    while (!search.step()) {}
                    check(search.verifiedResult() == search.result(), "Allocation lost verified receipt");
                    return search.result();
                } finally { search.discard(); }
            }
            case "cyclic" -> {
                try (var search = new CountCyclicStockSearch<>(compiler, "goal", 1, stock, Set.of(), seeds,
                        Set.of(), preserve, true, budget, now)) {
                    while (!search.step()) {}
                    return search.result();
                }
            }
            case "demand" -> {
                try (var search = new CountDemandSearch<>(compiler, "goal", 1, stock, Set.of(), seeds,
                        Set.of(), preserve, true, budget, now)) {
                    while (!search.step()) {}
                    return search.result();
                }
            }
            case "paired" -> {
                try (var search = new CountProposals<>(compiler, "goal", 1, stock, Set.of(), null, seeds,
                        Set.of(), preserve, true, true, budget, now)) {
                    while (!search.step()) {}
                    return search.result();
                }
            }
            default -> throw new AssertionError(producer);
        }
    }

    private static void retain(GraphPlanningWork<String> owner, PlanningBudget budget, GraphPlan<String> found,
                               Map<String, Long> stock) {
        long work = budget.nodes();
        for (var limit : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.TIMEOUT,
                PlanningStatus.Stop.MEMORY_LIMIT)) {
            var retained = owner.limited(new PlanningBudget.Exhausted(limit));
            check(retained.status().executable() && retained.missingExact().isEmpty(), "Verified word lost at " + limit);
            check(retained.steps() == found.steps() && retained.seeds().equals(found.seeds()), "Retained witness changed");
            execute(retained, stock);
            check(budget.nodes() == work, "Deadline harvesting started additional search or verification");
        }
    }

    private static void ordinaryProposalsStayUnverified() {
        for (var status : List.of(PlanningStatus.funded(), PlanningStatus.refill(false), PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE))) {
            var budget = budget();
            var stock = Map.of("goal", 1L);
            var proposal = new GraphPlan<String>("goal", 1, false, new PlanStep.Sequence(List.of()), Map.of(),
                    Map.of("goal", BigInteger.ONE), Map.of(),
                    status.plan() == PlanningStatus.Plan.REFILL ? Map.of("goal", BigInteger.ONE) : Map.of(), status, 0, 0);
            var owner = new GraphPlanningWork<>(new GraphCompiler<>(List.of(recipe())), "goal", 1, stock,
                    false, true, budget).reuseCandidate(proposal);
            try {
                check(!owner.step() && owner.latest().plan() == null, "Unverified ordinary proposal escaped");
                var result = owner.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                check(!result.status().executable(), "Unverified ordinary proposal was retained: " + status);
            } finally { owner.close(); }
            check(budget.reservedBytes() == 0, "Unverified control leaked workspace");
        }
    }

    private static void missingCountsStayMissing() {
        for (var scope : PlanChannel.Scope.values()) {
            var compiler = new GraphCompiler<>(List.of(recipe()));
            var budget = budget();
            var order = new PlanChannel<String>(1);
            try (var search = new IntegerCountSearch<>(compiler, "goal", 1, Map.of("seed", 1L), Map.of(),
                    Set.of(), Set.of(), false, true, budget, System.nanoTime())) {
                search.forward(order, scope);
                while (!search.step()) {}
                check(search.result() == null && order.latest().plan() == null, "Unfunded control produced a witness");
                check(order.latest().status().originalInfeasible() == (scope == PlanChannel.Scope.EXACT && search.infeasible()),
                        "Negative count result escaped its domain");
            }
            check(budget.reservedBytes() == 0, "Negative count control leaked workspace");
        }
    }

    private static GraphRecipe<String> recipe() {
        return new GraphRecipe<>("craft", "craft", List.of(new GraphRecipe.Slot<>("raw", 1),
                new GraphRecipe.Slot<>("seed", 1)), Map.of("goal", 1L, "seed", 1L));
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 8_000_000, 64L << 20, () -> false, System::nanoTime); }

    /** Independent explicit interpreter; this control has only one recipe run. */
    private static void execute(GraphPlan<String> plan, Map<String, Long> stock) {
        var held = new HashMap<>(plan.initialExact());
        held.forEach((key, amount) -> check(amount.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) <= 0,
                "Plan borrowed nonexistent inventory"));
        execute(plan.steps(), plan.recipes(), held);
        check(held.getOrDefault("goal", BigInteger.ZERO).compareTo(BigInteger.valueOf(plan.amount())) >= 0, "Missing delivery");
        plan.seeds().forEach((key, amount) -> check(held.getOrDefault(key, BigInteger.ZERO).compareTo(BigInteger.valueOf(amount)) >= 0,
                "Missing terminal seed"));
    }

    private static void execute(PlanStep step, Map<String, GraphRecipe<String>> recipes, Map<String, BigInteger> held) {
        if (step instanceof PlanStep.Batch batch) {
            check(batch.runs() <= 4, "Control unexpectedly requires a long execution");
            var recipe = recipes.get(batch.recipe());
            for (long run = 0; run < batch.runs(); run++) {
                for (var input : recipe.inputs().entrySet()) {
                    BigInteger amount = BigInteger.valueOf(input.getValue());
                    check(held.getOrDefault(input.getKey(), BigInteger.ZERO).compareTo(amount) >= 0, "Unfunded prefix");
                    held.merge(input.getKey(), amount.negate(), BigInteger::add);
                }
                recipe.outputs().forEach((key, amount) -> held.merge(key, BigInteger.valueOf(amount), BigInteger::add));
            }
        } else if (step instanceof PlanStep.Sequence sequence) {
            sequence.children().forEach(child -> execute(child, recipes, held));
        } else if (step instanceof PlanStep.Repeat repeat) {
            check(repeat.times() <= 4, "Control unexpectedly repeats a long execution");
            for (long n = 0; n < repeat.times(); n++) execute(repeat.body(), recipes, held);
        }
    }

    private static void check(boolean condition, String detail) { checks++; if (!condition) throw new AssertionError(detail); }
}
