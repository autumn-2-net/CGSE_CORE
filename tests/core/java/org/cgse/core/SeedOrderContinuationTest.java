// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

import static org.cgse.core.BackwardCoverability.Result.*;

/** A secondary witness never owns the remaining supply search or its proof. */
public final class SeedOrderContinuationTest {
    private static final Set<String> SIDES = Set.of("cover.pdr", "cover.induction", "cover.forward");
    private static final long MEMORY = 16L << 20;
    private static final Map<String, BigInteger> OPEN = Map.of("ore", BigInteger.ONE, "bar", BigInteger.ONE);
    private static final Map<String, BigInteger> GOAL = Map.of("part", BigInteger.ONE);
    private static final PlanStep RETAINED = new PlanStep.Sequence(List.of(
            new PlanStep.Batch("cut", 1), new PlanStep.Batch("join", 1)));

    private static GraphRecipe<String> rule(String id, String in, String out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, 1)), Map.of(out, 1L));
    }

    private static void test(Set<String> disabled, boolean release) {
        var budget = new PlanningBudget(0, 100_000, MEMORY, () -> false, System::nanoTime).disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
        var cut = rule("cut", "bar", "piece");
        var join = rule("join", "piece", "part");
        var make = rule("make", "ore", "part");
        var rules = Map.of("cut", cut, "join", join, "make", make);
        // The new direct source can spend ore, while the retained two-step
        // word spends bar. They are incomparable on the original inventory.
        var general = new BackwardCoverability<>(List.of(make, cut, join), OPEN, GOAL, Set.of(), List.of(), budget);
        general.retainFrontier();
        var observed = new HashSet<String>();
        try (var search = new SeedOrderSearch<>(general, () -> {
            if (disabled.contains("graph.seeds.reorder")) throw new AssertionError("Disabled reorder instantiated");
            return new IncumbentOrder<>(RETAINED, rules, OPEN, GOAL, Set.of(), GraphMode.FULL, budget);
        }, budget)) {
            do {
                while (search.step() != TaskState.FINISHED) {}
                if (search.result() == CLOSED) throw new AssertionError("A local rejection refuted the whole stock");
                if (search.result() != WITNESS) break;
                var program = search.witness();
                var initial = new HashMap<>(SequenceSummary.of(program, rules).required());
                initial.values().removeIf(BigInteger.ZERO::equals);
                if (release) search.trim(Long.MAX_VALUE, PlanningBudget.Pressure.RETIRE);
                var plan = new GraphPlan<>("part", 1, false, program, rules, initial, Map.of(), Map.of(),
                        GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
                if (initial.size() != 1 || !OPEN.entrySet().containsAll(initial.entrySet()))
                    throw new AssertionError("Wrong physical debit " + initial);
                observed.addAll(initial.keySet());
            } while (observed.size() < 2 && search.resumeAfterRejection());
        }
        if (observed.isEmpty() || !release && !disabled.contains("graph.seeds.reorder") && !observed.equals(OPEN.keySet()))
            throw new AssertionError("Lost competing order " + observed + " disabled=" + disabled);
        if (budget.reservedBytes() != 0 || !Collections.disjoint(disabled, budget.algorithmMetrics().algorithms().keySet()))
            throw new AssertionError("Stock service leaked " + disabled);
    }

    public static void main(String[] args) {
        for (var disabled : List.of(Set.<String>of(), SIDES, Set.of("graph.seeds.reorder")))
            for (boolean release : List.of(false, true)) test(disabled, release);
    }
}
