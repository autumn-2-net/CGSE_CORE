// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A returned column is interpreted in the exact ordered domain it came from. */
public final class CountWordBindingTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 4L << 20, () -> false, System::nanoTime);
    }

    private static GraphRecipe<String> recipe(String id, String key, Map<String, Long> credit) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1)), credit);
    }

    private static void restricted() {
        var source = recipe("kept", "raw", Map.of("part", 1L));
        var blocked = recipe("blocked", "raw", Map.of("part", 1L));
        var compiler = new GraphCompiler<>(List.of(source, blocked));
        for (int i = 0; i < 2; i++) {
            var b = budget();
            try (var search = new IntegerCountSearch<>(compiler, "part", 1, Map.of("raw", 1L), Map.of(),
                    Set.of(), Set.of("blocked"), true, true, b, 0)) {
                for (String id : List.of("blocked", new String("kept"))) {
                    try (var branch = search.proposal(new BigInteger[]{BigInteger.ONE}, new PlanStep.Batch(id, 1))) {
                        while (branch.state == IntegerCountBranch.State.OPEN) BranchTurns.drive(branch);
                        check(!search.confirmedInfeasible(), "rejected proposal escaped as proof");
                        if (id.equals("blocked")) {
                            check(search.confirmedPlan() == null, "used excluded binding");
                        } else {
                            var plan = search.confirmedPlan();
                            check(plan != null && plan.recipes().get(id) == source, "lost physical binding");
                            PlanVerifier.verify(plan);
                        }
                    }
                }
            }
            check(b.reservedBytes() == 0, "restricted replay leaked");
        }
    }

    private static void sparse(boolean reverse) {
        var sources = new ArrayList<GraphRecipe<String>>();
        sources.add(recipe("a", "x", Map.of("y", 1L)));
        sources.add(recipe("b", "y", Map.of("x", 1L, "part", 1L)));
        for (int i = 0; i < 512; i++) sources.add(recipe("other" + i, "raw" + i, Map.of("part", 1L)));
        if (reverse) Collections.reverse(sources);
        var compiler = new GraphCompiler<>(sources);
        var budget = budget();
        int pairs = 80;
        PlanStep word = new PlanStep.Sequence(List.of());
        for (int i = 0; i < pairs; i++)
            word = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1), word));
        var columns = compiler.countClosure("part", Set.of(), Set.of(), budget).recipes();
        var counts = columns.stream().map(recipe -> recipe.id().startsWith("other") ?
                BigInteger.ZERO : BigInteger.valueOf(pairs)).toArray(BigInteger[]::new);
        try (var search = new IntegerCountSearch<>(compiler, "part", pairs, Map.of("x", 1L),
                Map.of(), Set.of(), Set.of(), false, true, budget, 0);
             var branch = search.proposal(counts, word)) {
            while (branch.state == IntegerCountBranch.State.OPEN) BranchTurns.drive(branch);
            var plan = search.confirmedPlan();
            check(plan != null && plan.recipes().size() == 2, "unused alternatives consumed every fold frame");
            check(plan.initialExact().equals(Map.of("x", BigInteger.ONE)), "lost startup inventory");
            PlanVerifier.verify(plan);
        }
        check(budget.reservedBytes() == 0, "sparse replay leaked");
    }

    public static void main(String[] args) {
        restricted();
        sparse(false);
        sparse(true);
    }
}
