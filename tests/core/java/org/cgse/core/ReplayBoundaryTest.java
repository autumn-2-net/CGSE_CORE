// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Count and output statistics are not a production prerequisite if net delivery covers the order. */
public final class ReplayBoundaryTest {
    private static Object field(Object obj, String name) throws Exception {
        var f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(obj);
    }
    private static long run(int length, boolean next, boolean force, boolean preserve, long limit,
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
                GraphPlan.Result.FEASIBLE, 0, 0);
        RefillWordPruningTest.literalVerify(plan, stock, Set.of());
        var b = new PlanningBudget(0, limit, 4_000_000, 8192, 64L << 20,() -> false, System::nanoTime, next);
        var c = new GraphCompiler<>(List.copyOf(recipes.values()));
        var owner = new GraphPlanningWork<>(c, "G", 1, stock, preserve, force, b).reuseCandidate(plan);
        try {
            long paid = -1;
            while (!owner.step()) {
                Object replay = field(owner, "reuseVerification");
                if (replay == null) continue;
                Object checking = field(replay, "verification");
                if (!preserve && checking != null && paid  == -1 && (int)field(checking, "phase") >= 2)
                    paid = b.searchWork();
            }
            var answer = owner.result();
            if (paid < 0) paid = b.searchWork();
            if (answer.feasible() != success || !success && answer.result() != GraphPlan.Result.SEARCH_LIMIT)
                throw new AssertionError("replay handoff " + answer.result());
            if (success) {
                if (answer.steps() != plan.steps() || answer.result() != GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL)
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
        for (boolean next : new boolean[]{true, false}) {
            for (boolean force : new boolean[]{true, false}) {
                for (boolean preserve : new boolean[]{true, false}) {
                    for (int count : new int[]{1, 51, 173}) {
                        long paid = run(count, next, force, preserve, 4_000_000, true);
                        if (paid <= 1) throw new AssertionError("missing paid boundary");
                        run(count, next, force, preserve, paid - 1, false);
                        run(count, next, force, preserve, paid, true);
                    }
                }
            }
        }
    }
}
