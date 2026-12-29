// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Optional refinement must keep original executable candidates and their owners. */
public final class CountRefinementOwnershipTest {
    private static final long MEMORY = 64L << 20;
    private static int checks;

    public static void main(String[] args) {
        originalBeforeOptional();
        originalUnderMemoryPressure();
        allocationContinuation();
        startupContinuation();
        System.out.println("CountRefinementOwnershipTest PASS: checks=" + checks);
    }

    private static void originalBeforeOptional() {
        var recipes = List.of(r("finish", Map.of("raw", 1L), Map.of("goal", 1L)));
        var stock = Map.of("raw", 1L);
        var budget = budget();
        try (var search = new CountCyclicStockSearch<>(new GraphCompiler<>(recipes), "goal", 1,
                stock, Set.of(), Map.of(), Set.of(), false, true, budget, 0)) {
            // Drive actual count and order transitions. The stock covers exactly one firing.
            finish(search);
            check(search.result() != null && search.result().feasible(), "Original witness lost its final scheduling quota");
            check(search.result().patternTimesExact().equals(Map.of("finish", BigInteger.ONE)),
                    "Original delivery acquired unnecessary full-stock work");
        }
        check(budget.reservedBytes() == 0, "Original priority leaked memory");
    }

    private static void originalUnderMemoryPressure() {
        var recipe = r("craft", Map.of("raw", 1L), Map.of("goal", 1L));
        var budget = budget();
        try (var search = demand(List.of(recipe), Map.of("raw", 1L), budget)) {
            check(!search.step(), "Simple proposal failed preparation");
            // Keep a competing owner's reservation live across validation.
            long held = budget.availableBytes() / 2;
            budget.reserve(held);
            try {
                finish(search);
                check(search.result() != null && search.result().feasible(), "Lost funded counts under pressure");
                check(search.result().patternTimesExact().equals(Map.of("craft", BigInteger.ONE)), "Wrong firing");
                check(budget.reservedBytes() >= held, "Borrowed owner was released");
            } finally { budget.release(held); }
        }
        check(budget.reservedBytes() == 0, "Initial schedule pressure leaked memory");
        var bareBudget = budget();
        try (var model = RecipeCountModel.forShell(List.of(recipe), Map.of("goal", BigInteger.ONE),
                Map.of("raw", 1L), Set.of(), bareBudget)) {
            long held = bareBudget.availableBytes() - 32; bareBudget.reserve(held);
            try (var projection = new CountRefinedProjection<>(model, bareBudget, 128, false,
                    new BigInteger[]{BigInteger.ONE})) {
                while (!projection.step()) {}
                check(projection.result() != null && !projection.reject(),
                        "Optional bookkeeping refusal discarded a completed original candidate");
            } finally { bareBudget.release(held); }
        }
        check(bareBudget.reservedBytes() == 0, "Bare projection retained optional memory");
    }

    private static void allocationContinuation() {
        var budget = budget();
        var rows = List.of(
                new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE.negate(), 1, BigInteger.ONE.negate()), BigInteger.ONE.negate()),
                new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ONE),
                new ExactLinearProgram.Constraint(Map.of(1, BigInteger.ONE), BigInteger.ONE));
        for (var order : List.of(new int[]{0, 1}, new int[]{1, 0})) {
            var producers = List.of(order, new int[0], new int[0]);
            try (var search = new CountDemandAllocation(2, rows, producers, budget)) {
                var alternatives = new HashSet<List<BigInteger>>();
                do {
                    while (!search.step()) {}
                    var point = search.result();
                    if (point == null) break;
                    check(alternatives.add(List.of(point)), "Rejected allocation repeated");
                } while (search.reject());
                check(alternatives.equals(Set.of(List.of(BigInteger.ZERO, BigInteger.ONE),
                        List.of(BigInteger.ONE, BigInteger.ZERO))), "Lost reversible source alternative");
            }
        }
        check(budget.reservedBytes() == 0, "Refined allocation leaked the original allocator");
    }

    private static void startupContinuation() {
        var recipes = List.of(r("supply", Map.of("ore", 1L), Map.of("a", 1L)),
                r("gate", Map.of("a", 2L), Map.of("a", 2L, "goal", 1L)));
        var stock = Map.of("a", 1L, "ore", 8L);
        var budget = budget();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("goal", BigInteger.ONE), stock, Set.of(), budget)) {
            var originalRows = List.copyOf(model.constraints); var originalGoals = new LinkedHashMap<>(model.goals);
            var bad = new BigInteger[model.recipes.size()];
            for (int i = 0; i < bad.length; i++) bad[i] = model.recipes.get(i).id().equals("gate") ? BigInteger.ONE : BigInteger.ZERO;
            try (var projection = new CountRefinedProjection<>(model, budget, 128, false, bad)) {
                while (!projection.step()) {}
                check(Arrays.equals(projection.result(), bad), "Count-feasible origin hidden");
                check(projection.reject(), "Startup fixture could not refine the blocked candidate");
                while (!projection.step()) {}
                check(projection.result() != null, "Startup fixture did not find the funded guard branch");
                for (int i = 0; i < bad.length; i++)
                    check(projection.result()[i].signum() > 0, "Missing startup contribution");
                if (projection.reject()) {
                    while (!projection.step()) {}
                    check(projection.result() == null || !Arrays.equals(projection.result(), bad), "Reused unfunded gate");
                }
            }
            check(model.constraints.equals(originalRows) && model.goals.equals(originalGoals),
                    "Startup goal overlay escaped into original rows");
        }
        try (var search = demand(recipes, stock, budget)) {
            finish(search);
            check(search.result() != null && search.result().feasible(), "Startup repair lost executable route");
            check(search.result().patternTimesExact().equals(Map.of("supply", BigInteger.ONE, "gate", BigInteger.ONE)),
                    "Stock not reused for the first gate");
        }
        check(budget.reservedBytes() == 0, "Startup owner restoration leaked memory");
    }

    private static CountDemandSearch<String> demand(List<GraphRecipe<String>> recipes, Map<String, Long> stock, PlanningBudget budget) {
        return new CountDemandSearch<>(new GraphCompiler<>(recipes), "goal", 1, stock, Set.of(), Map.of(), Set.of(),
                false, true, budget, 0);
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 16_000_000, MEMORY, () -> false, System::nanoTime); }
    private static GraphRecipe<String> r(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, inputs.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), outputs);
    }
    private static void finish(CountCyclicStockSearch<?> search) { while (!search.step()) {} }
    private static void finish(CountDemandSearch<?> search) { while (!search.step()) {} }
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
}
