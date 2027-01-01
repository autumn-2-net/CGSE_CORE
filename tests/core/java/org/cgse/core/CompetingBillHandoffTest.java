// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Two physical purchases share a and f, but neither can pay for the other. */
public final class CompetingBillHandoffTest {
    private static final Map<String, BigInteger> A = Map.of("a", BigInteger.TWO, "f", BigInteger.ONE);
    private static final Map<String, BigInteger> B = Map.of("a", BigInteger.ONE, "f", BigInteger.ONE, "b", BigInteger.ONE);

    private static GraphCompiler<String> compiler(boolean expansion) {
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put("g", 3L);
        outputs.put("waste", 1L);
        var second = expansion
                ? List.of(new GraphRecipe.Slot<>("f", 2), new GraphRecipe.Slot<>("a", 1))
                : List.of(new GraphRecipe.Slot<>("b", 1), new GraphRecipe.Slot<>("f", 1), new GraphRecipe.Slot<>("a", 1));
        return new GraphCompiler<>(List.of(
                new GraphRecipe<>("p0", "p0", List.of(new GraphRecipe.Slot<>("a", 2),
                        new GraphRecipe.Slot<>("f", 1)), outputs),
                new GraphRecipe<>("p1", "p1", second, Map.of("g", expansion ? 4L : 2L))));
    }

    private static void scan(PlanningScheduler scheduler, boolean bounded, boolean expansion) throws Exception {
        var seen = new HashSet<Map<String, BigInteger>>();
        var expected = Set.of(A, expansion ? Map.of("f", BigInteger.TWO, "a", BigInteger.ONE) : B);
        int amount = expansion ? 3 : 2;
        // Both payments fit the small search envelope. Check the set and
        // proof scope on both sides of a stop, independent of which led first.
        for (long work = 800; work <= 1_050; work += 5) {
            var budget = new PlanningBudget(0, work, 2_000_000, 0, 32L << 20, () -> false, System::nanoTime);
            var request = new RequestPlanningWork<>(compiler(expansion), "g", amount, Map.of(), Set.of(), null, false, false,
                    "DEFAULT", CatalystPolicy.MINIMAL, false, bounded, budget, () -> false, ignored -> {});
            var answer = scheduler.submit(request, budget).get(10, TimeUnit.SECONDS);
            if (budget.reservedBytes() != 0 || request.latest().status().originalInfeasible() == bounded ||
                    bounded != answer.status().conditionalPreview() ||
                    !bounded && answer.status().plan() != PlanningStatus.Plan.REFILL)
                throw new AssertionError("Receipt scope or memory at " + work + ": " + answer.status());
            var words = new ArrayList<>(answer.alternatives());
            words.add(answer);
            var bills = new HashSet<Map<String, BigInteger>>();
            for (var word : words) {
                AnytimeCaptureChecks.replay(word, Map.of(), "g", amount);
                if (word.status().executable() || bounded && !word.status().conditionalPreview())
                    throw new AssertionError("Unfunded or unscoped word " + word.status());
                bills.add(word.missingExact());
            }
            if (!bills.containsAll(seen))
                throw new AssertionError("Lost payment for " + amount + " at " + work + ": " + bills);
            seen.addAll(bills);
        }
        if (!seen.containsAll(expected)) throw new AssertionError("Missing payments inside window " + seen);
    }

    public static void main(String[] args) throws Exception {
        try (var scheduler = new PlanningScheduler(1, 2, 1, 1_000_000)) {
            for (boolean expansion : new boolean[]{false, true}) {
                scan(scheduler, false, expansion);
                scan(scheduler, true, expansion);
            }
        }
    }
}
