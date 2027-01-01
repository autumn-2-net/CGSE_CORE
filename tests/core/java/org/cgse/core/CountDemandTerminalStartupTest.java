// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A terminal projection can pay a restart token without buying the token itself. */
public final class CountDemandTerminalStartupTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            var routes = new ArrayList<>(List.of(
                    recipe("load", Map.of("A", 1L, "ore", 1L), "B", 1),
                    recipe("turn", Map.of("B", 1L), "C", 1),
                    recipe("grow", Map.of("C", 1L), "A", 3),
                    recipe("deliver", Map.of("A", 4L), "T", 1)));
            if (reverse) Collections.reverse(routes);
            var compiler = new GraphCompiler<>(routes);
            for (long stock : new long[]{1, 0, 1}) verify(compiler, stock, true);
            verify(compiler, 0, false);
        }
        System.out.println("CountDemandTerminalStartupTest PASS");
    }

    private static void verify(GraphCompiler<String> compiler, long ore, boolean preserve) {
        // load, turn, grow, deliver spends one ore and leaves two A.
        // Without ore, delivery would empty {A,B,C}, which has no other inflow.
        var stock = Map.of("A", 4L, "ore", ore);
        var expected = preserve && ore == 0 ? Map.of("ore", BigInteger.ONE) : Map.of();
        var budget = new PlanningBudget(0, 800_000, 64L << 20, () -> false, System::nanoTime);
        try (var search = new CountDemandSearch<>(compiler, "T", 1, stock, Set.of("ore"), Map.of(),
                Set.of(), preserve, true, budget, System.nanoTime()).terminalBoundary(Set.of())) {
            while (!search.step()) {}
            var plan = search.result();
            if (plan == null || !expected.equals(plan.missingExact()) || plan.status().executable() != expected.isEmpty())
                throw new AssertionError("Wrong terminal payment");
            var paid = plan.status().executable() ? plan : plan.fundedForVerification();
            PlanVerifier.verify(paid);
            PlanVerifier.verifyRuntimeInventory(paid);
            var need = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", 1, plan.seeds());
            need.forEach((key, amount) -> {
                var have = BigInteger.valueOf(stock.getOrDefault(key, 0L));
                if (amount.compareTo(have.add(plan.missingExact().getOrDefault(key, BigInteger.ZERO))) > 0)
                    throw new AssertionError("Unfunded debit");
            });
            var word = SequenceSummary.of(plan.steps(), plan.recipes());
            if (!word.delta("T").equals(BigInteger.ONE) ||
                    !word.delta("ore").equals(preserve ? BigInteger.ONE.negate() : BigInteger.ZERO) ||
                    !word.delta("A").equals(BigInteger.valueOf(preserve ? -2 : -4)))
                throw new AssertionError("Wrong delivery or restart balance");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained terminal workspace");
    }

    private static GraphRecipe<String> recipe(String id, Map<String, Long> inputs, String output, long amount) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream()
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), Map.of(output, amount));
    }
}