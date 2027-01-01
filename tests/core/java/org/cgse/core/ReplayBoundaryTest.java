// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Count and output statistics are not a production prerequisite if net delivery covers the order. */
public final class ReplayBoundaryTest {
    private static long run(int length, boolean force, boolean preserve, long limit,
                            boolean success) throws Exception {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        List<PlanStep> steps = new ArrayList<>();
        String last = "R";
        for (int i = 0; i < length; i++) {
            var id = "s" + i;
            var key = i == length - 1 ? "G" : "S" + i;
            recipes.put(id, MissingMaterialExpansionTest.recipe(id, Map.of(last, 1L), Map.of(key, 1L)));
            steps.add(new PlanStep.Batch(id, 1));
            last = key;
        }
        Map<String, Long> stock = Map.of("R", 1L);
        var plan = new GraphPlan<>("G", 1, preserve, new PlanStep.Sequence(steps), recipes, stock, Map.of(), Map.of(),
                PlanningStatus.funded(), 0, 0);
        RefillWordPruningTest.literalVerify(plan, stock, Set.of());
        var b = new PlanningBudget(0, limit, 4_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var c = new GraphCompiler<>(List.copyOf(recipes.values()));
        var owner = new GraphPlanningWork<>(c, "G", 1, stock, preserve, force, b).reuseCandidate(plan);
        try {
            long paid = -1;
            do {
                boolean done = owner.step();
                var issued = owner.latest().plan();
                if (paid < 0 && issued != null) {
                    if (!issued.status().executable() || issued.steps() != plan.steps())
                        throw new AssertionError("wrong first proposal " + issued.status());
                    paid = b.searchWork();
                }
                if (done) break;
            } while (true);
            var answer = owner.result();
            if (success != (paid >= 0)) throw new AssertionError("incorrect publication boundary " + paid);
            if (answer.status().executable() != success || !success && answer.status().stop() != PlanningStatus.Stop.SEARCH_LIMIT)
                throw new AssertionError("replay handoff " + answer.status());
            if (success) {
                if (answer.steps() != plan.steps() || answer.status().plan() != PlanningStatus.Plan.FUNDED)
                    throw new AssertionError("wrong witness or certificate");
                PlanVerifier.verify(answer);
            }
            return paid;
        } finally {
            owner.close();
            if (b.reservedBytes() != 0 || c.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("leaked replay");
        }
    }

    public static void main(String[] args) throws Exception {
        for (int count : List.of(1, 51, 173)) for (boolean preserve : List.of(true, false)) {
            long ordinary = 0;
            for (boolean force : List.of(false, true)) {
                long paid = run(count, force, preserve, 4_000_000, true);
                if (paid <= 1) throw new AssertionError("missing paid boundary");
                if (!force) ordinary = paid;
                else if (paid != ordinary) throw new AssertionError("charged gross recount for net delivery");
                run(count, force, preserve, paid - 1, false);
                run(count, force, preserve, paid, true);
            }
        }
    }
}
