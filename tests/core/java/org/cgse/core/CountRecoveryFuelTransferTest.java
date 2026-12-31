// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicLong;

import static org.cgse.core.CountChainScheduleTest.check;
import static org.cgse.core.CountChainScheduleTest.recipe;

/** Only complete, funded words transfer their storage to the enclosing recovery. */
public final class CountRecoveryFuelTransferTest {
    private enum Outcome { WORD, UNKNOWN, NO_SEED, CANCEL, REJECT }
    private static final String GREEDY = "count_burn_greedy", FIXED = "count_burn_fixed";
    private static final String COUNTS = "count_burn_counts", ROUNDING = "count_burn_rounding";

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            for (boolean joint : List.of(false, true)) {
                run(reverse, joint, 11, Set.of(), Outcome.NO_SEED);
                run(reverse, joint, 4, Set.of(), Outcome.UNKNOWN);
                run(reverse, joint, 5, Set.of(), Outcome.CANCEL);
                run(reverse, joint, 5, Set.of(), Outcome.REJECT);
                run(reverse, joint, 5, joint ? Set.of(COUNTS, ROUNDING) : Set.of(GREEDY, FIXED), Outcome.UNKNOWN);
            }
            // Saving 5 fuel for 3 catalyst leaves just one catalyst. We need
            // to save 6, so only the second route can be burned.
            run(reverse, false, 5, Set.of(FIXED), Outcome.UNKNOWN);
            run(reverse, false, 5, Set.of(GREEDY), Outcome.WORD);
            run(reverse, true, 5, Set.of(ROUNDING), Outcome.WORD);
            run(reverse, true, 5, Set.of(COUNTS), Outcome.WORD);
            run(reverse, false, 11, Set.of(FIXED), Outcome.WORD);
        }
        System.out.println("Fixed and joint fuel allocation, retirement, disabled services and interrupted lifts passed");
    }

    private static void run(boolean reverse, boolean joint, long fuel, Set<String> disabled, Outcome expected) {
        var recipes = new ArrayList<>(List.of(
                recipe("r0", Map.of("C", 3L, "U", 1L, "F", 5L), Map.of("C", 3L, "X", 1L)),
                recipe("b0", Map.of("C", 3L, "U", 1L), Map.of("X", 1L)),
                recipe("r1", Map.of("C", 4L, "V", 1L, "F", 6L), Map.of("C", 4L, "Y", 1L)),
                recipe("b1", Map.of("C", 4L, "V", 1L), Map.of("Y", 1L)),
                recipe("deliver", Map.of("X", 1L, "Y", 1L), Map.of("G", 1L))));
        if (reverse) Collections.reverse(recipes);
        var stock = Map.of("C", 4L, "U", 1L, "V", 1L, "F", fuel);
        var budget = new PlanningBudget(0, 200_000, 1L << 20, () -> false, System::nanoTime).disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
        var retained = new AtomicLong();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("G", BigInteger.ONE), stock, Set.of(), budget)) {
            var allocation = CountRecoveryFuel.compile(model, recipes, budget);
            var free = new LinkedHashMap<String, GraphRecipe<String>>();
            var steps = new ArrayList<PlanStep>();
            allocation.recipes().forEach(r -> free.put(r.id(), r));
            free.keySet().stream().filter(k -> !k.equals("deliver")).forEach(k -> steps.add(new PlanStep.Batch(k, 1)));
            steps.add(new PlanStep.Batch("deliver", 1));
            var plan = new GraphPlan<>("G", 1, false, new PlanStep.Sequence(steps), free, stock, Map.of(), Map.of(),
                    GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            if (expected == Outcome.NO_SEED) allocation.initialStock(Map.of("U", 1L, "V", 1L, "F", fuel));
            long pressure = fuel == 11 && expected == Outcome.WORD ? budget.availableBytes() - (5L << 10) : 0;
            budget.reserve(pressure);
            long base = budget.reservedBytes(), before = budget.searchWork();
            var reject = new IllegalStateException("closed owner");
            java.util.function.LongConsumer retain = bytes -> {
                if (expected == Outcome.REJECT) throw reject;
                check(bytes > 0 && retained.compareAndSet(0, bytes), "second or empty transfer");
            };
            try (var work = joint ? allocation.repair(plan, retain) : allocation.fixed(plan, retain)) {
                try {
                    while (!work.step()) {
                        check(work.result() == null && retained.get() == 0, "premature transfer");
                        if (expected == Outcome.CANCEL && budget.algorithmMetrics().algorithms().values().stream()
                                .anyMatch(a -> a.events().containsKey(AlgorithmEvent.CANDIDATE))) budget.cancel();
                    }
                    check(expected != Outcome.CANCEL && expected != Outcome.REJECT, "missed interruption");
                } catch (CancellationException cancelled) {
                    if (expected != Outcome.CANCEL) throw cancelled;
                } catch (IllegalStateException rejected) {
                    if (rejected != reject) throw rejected;
                }
                boolean success = expected == Outcome.WORD;
                check((work.result() != null) == success && (retained.get() != 0) == success, "partial lift " + expected);
                check(budget.reservedBytes() == base + retained.get(), "retained private allocation on completion");
                check(plan.knownPatternTimes() == null, "populated an unowned plan index");
                var usage = budget.algorithmMetrics().algorithms();
                check(Collections.disjoint(usage.keySet(), disabled), "disabled service started");
                if (disabled.size() == 2) check(budget.searchWork() == before, "indexed a disabled program");
                if (success) {
                    String producer = budget.sourceOf(work.result());
                    check(producer != null && usage.get(producer).events().getOrDefault(AlgorithmEvent.CANDIDATE, 0L) == 1,
                            "lost or duplicate producer " + producer);
                    if (joint) {
                        // Each route has a run and a burn column, and at
                        // least the two-term constraint burns <= runs.
                        int n = free.size() - 1;
                        check(usage.get(producer).peakVisitBytes() >= CountLcg.workspaceBytes(2 * n, n, 2L * n),
                                "joint trail allocated outside its service");
                    } else if (fuel == 5) {
                        check(usage.get(FIXED).peakVisitBytes() > 0, "fixed solver setup escaped accounting");
                    }
                    var real = new LinkedHashMap<String, GraphRecipe<String>>();
                    recipes.forEach(r -> real.put(r.id(), r));
                    var verified = new GraphPlan<>("G", 1, false, work.result(), real, stock, Map.of(), Map.of(),
                            GraphPlan.Result.FEASIBLE, 0, 0);
                    PlanVerifier.verify(verified);
                    PlanVerifier.verifyRuntimeInventory(verified);
                }
                long after = budget.searchWork();
                check(work.step() && after == budget.searchWork(), "restarted terminal allocation");
            } finally {
                budget.release(pressure);
            }
        } finally {
            budget.release(retained.get());
        }
        check(budget.reservedBytes() == 0, "fuel accounting leaked");
    }
}
