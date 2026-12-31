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

    // Reject an unfunded physical order, retire its producer and try
    // the vector on its own. The replay fits without opening integer rows.
    private static void detached(boolean reverse, boolean funded) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 4096; i++)
            recipes.add(recipe("r" + i, "k" + i, Map.of("out", 1L)));
        if (reverse) Collections.reverse(recipes);
        var compiler = new GraphCompiler<>(recipes);
        var budget = budget();
        long count = (1L << 49) - 1;
        var vector = compiler.countClosure("out", Set.of(), Set.of(), budget).recipes().stream()
                .map(r -> r.id().equals("r0") ? BigInteger.valueOf(count) : BigInteger.ZERO)
                .toArray(BigInteger[]::new);
        // k2 still suffices in the unfunded-vector case.
        try (var search = new IntegerCountSearch<>(compiler, "out", count, Map.of(funded ? "k0" : "k2", count),
                Map.of(), Set.of(), Set.of(), false, true, budget, 0);
             var branch = search.proposal(vector, new PlanStep.Batch("r1", count))) {
            while (branch.state == IntegerCountBranch.State.OPEN) BranchTurns.drive(branch);
            check(search.confirmedPlan() == null && !search.confirmedInfeasible(), "invalid order accepted");
            try (var retry = search.resumeUnresolved(branch)) {
                check(retry != null && !retry.owesCoverage(), "lost vector or inherited proof scope");
                while (retry.state == IntegerCountBranch.State.OPEN) BranchTurns.drive(retry);
                check(!search.confirmedInfeasible(), "proposal closed alternatives");
                var plan = search.confirmedPlan();
                if (funded) {
                    check(plan != null && plan.initialExact().equals(Map.of("k0", BigInteger.valueOf(count))),
                            "failed to deliver the sparse vector");
                    PlanVerifier.verify(plan);
                } else {
                    check(plan == null, "unfunded counts delivered");
                    check(search.resumeUnresolved(retry) == null, "duplicate vector replay");
                }
            }
        }
        check(budget.reservedBytes() == 0, "detached vector leaked");
    }

    public static void main(String[] args) {
        detached(false, true);
        detached(true, true);
        detached(false, false);
        restricted();
        sparse(false);
        sparse(true);
    }
}
