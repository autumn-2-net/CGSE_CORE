// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;

/** Ordered arithmetic may transfer, conclusions about a different stock
 * or a binding with the same ID may not. */
public final class CountReverseFoldTest {
    public static void main(String[] args) {
        var budget = new PlanningBudget(0, 16_000, 16_000, 0, 1L << 20, () -> false, System::nanoTime, true);
        var rule = recipe(1);
        var stock = Map.of("A", 1L);
        CountReverseSchedule.Fold<String> fold;
        try (var input = CountScheduleInput.fixed(List.of(rule), Map.of("B", ONE), stock, Set.of(), budget);
             var reverse = new CountReverseSchedule<>(input, new BigInteger[]{ONE}, budget)) {
            while (!reverse.step()) {}
            fold = Objects.requireNonNull(reverse.fold());
        }
        check(budget, fold, rule, fold.word(), stock, true, true);
        check(budget, fold, rule, fold.word(), Map.of(), true, false);
        check(budget, fold, recipe(2), fold.word(), stock, false, false);
        check(budget, fold, recipe(2), fold.word(), Map.of("A", 2L), false, true);
        check(budget, fold, rule, new PlanStep.Batch("press", 2), stock, false, false);
        long previous = budget.reservedBytes();
        if (!budget.tryReserve(budget.availableBytes() - 1)) throw new AssertionError("No headroom");
        try {
            check(budget, fold, rule, fold.word(), stock, false, true);
        } finally {
            budget.release(budget.reservedBytes() - previous);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked state");
        System.out.println("CountReverseFoldTest PASS");
    }

    private static GraphRecipe<String> recipe(long input) {
        return new GraphRecipe<>("press", "press", List.of(new GraphRecipe.Slot<>("A", input)), Map.of("B", 1L));
    }

    private static void check(PlanningBudget budget, CountReverseSchedule.Fold<String> fold,
                              GraphRecipe<String> recipe, PlanStep word, Map<String, Long> stock,
                              boolean reusable, boolean accepted) {
        long before = budget.reservedBytes();
        try (var candidate = new AllocationSearch.Candidate<>(word, Map.of("press", recipe),
                "B", 1, stock, Map.of(), Set.of(), false, true, false, budget, System.nanoTime()).fromReverse(fold)) {
            while (!candidate.step()) {}
            if ((candidate.summary == fold.summary()) != reusable) throw new AssertionError("Wrong reuse " + word);
            if ((candidate.plan != null) != accepted) throw new AssertionError("Wrong stock verdict " + stock);
            if (accepted) {
                if ((candidate.plan.knownPatternTimes() != null) != reusable) throw new AssertionError("Wrong counts");
                if (!candidate.plan.patternTimesExact().equals(PlanCountComputation.of(word))) throw new AssertionError();
                PlanVerifier.verify(candidate.plan);
                PlanVerifier.verifyRuntimeInventory(candidate.plan);
            }
        }
        if (budget.reservedBytes() != before) throw new AssertionError("Fold memory not released");
    }
}
