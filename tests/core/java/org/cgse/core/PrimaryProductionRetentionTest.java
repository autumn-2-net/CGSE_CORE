// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.lang.reflect.Field;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Verified internal producers survive the coordinator's repeated validation boundary. */
public final class PrimaryProductionRetentionTest {
    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
    private static PlanningBudget.Exhausted exhaust(PlanningBudget budget) {
        try { budget.charge(budget.remainingWork() + 1); }
        catch (PlanningBudget.Exhausted limit) { return limit; }
        throw new AssertionError("budget not exhausted");
    }
    private static GraphCompiler<String> compiler() {
        return new GraphCompiler<>(List.of(new GraphRecipe<>("make", "make",
                List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("T", 1L))), GraphMode.ACYCLIC, null);
    }
    // A hostile, unverified archive cannot be produced through the public API.
    // Inject only the payload. Its verification and each release use the real coordinator.
    private static void inject(GraphPlanningWork<String> owner, GraphPlan<String> proposal) throws Exception {
        Field field = GraphPlanningWork.class.getDeclaredField("result");
        field.setAccessible(true);
        field.set(owner, proposal);
    }
    private static void verify(GraphPlan<String> plan, GraphMode mode) {
        check(plan.feasible(), "verified manufacturing incumbent was discarded");
        check(plan.patternTimes().equals(Map.of("make", 1L)), "producer word changed");
        check(mode != GraphMode.ACYCLIC || plan.result() == GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL,
                "restricted incumbent retained full proof scope");
        PlanVerifier.verify(plan);
    }
    private static void incumbentBoundary(GraphMode mode, boolean preserve) {
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(
                new GraphRecipe<>("craft", "craft", List.of(new GraphRecipe.Slot<>("raw", 1),
                        new GraphRecipe.Slot<>("blank", 1)), Map.of("goal", 1L)),
                new GraphRecipe<>("alt", "alt", List.of(new GraphRecipe.Slot<>("raw2", 1)), Map.of("goal", 1L))));
        var stock = Map.of("raw", 1L, "seed", 1L, "raw2", 1L, "blank", 1L);
        var seeds = preserve ? Map.of("seed", 1L) : Map.<String, Long>of();
        var work = new GraphPlanningWork<>(compiler, "goal", 2, stock, Set.of(), seeds, preserve, true, budget, mode);
        try {
            boolean done = false;
            while (!done && (work.latest().plan() == null || !work.latest().plan().feasible())) done = work.step();
            var receipt = work.latest().plan();
            check(receipt != null && receipt.feasible(), "producer failed to publish a real two-source witness");
            var limit = exhaust(budget);
            long consumed = budget.nodes();
            for (int export = 0; export < 2; export++) {
                var retained = work.limited(limit);
                check(retained.feasible() && retained.missingExact().isEmpty(), "verified incumbent lost at limit");
                check(retained.patternTimes().equals(Map.of("craft", 1L, "alt", 1L)) &&
                        retained.steps() == receipt.steps(), "two-source witness changed");
                check(retained.preserveSeeds() == preserve && retained.seeds().equals(seeds), "seed scope lost");
                check(mode == GraphMode.FULL || retained.result() == GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL,
                        "restricted incumbent retained full proof scope");
                PlanVerifier.verify(retained);
                PlanVerifier.verifyRuntimeInventory(retained);
                check(budget.nodes() == consumed, "harvesting restarted production search");
            }
        } finally { work.close(); }
        check(budget.reservedBytes() == 0, "incumbent boundary leaked workspace");
    }
    private static void alternativeBoundary(boolean stopAfterMain) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        var compiler = compiler();
        var stock = Map.of("raw", 1L, "seed", 1L);
        var seeds = Map.of("seed", 1L);
        var work = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of(), seeds,
                true, true, budget, GraphMode.ACYCLIC);
        var allocation = new AllocationSearch<>(compiler, "T", 1, stock, Set.of(), seeds,
                true, true, Set.of(), budget, System.nanoTime());
        try {
            while (!allocation.step()) {}
            var main = allocation.result(); verify(main, GraphMode.FULL);
            var targetSupply = new GraphPlan<>("T", 1, true, new PlanStep.Sequence(List.of()), Map.<String, GraphRecipe<String>>of(),
                    Map.of("T", 1L, "seed", 1L), seeds, Map.of("T", 1L), GraphPlan.Result.INCOMPLETE_MODEL, 0, 0);
            var wrongPreserve = new GraphPlan<>("T", 1, false, main.steps(), main.recipes(), main.initialExact(), seeds,
                    Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            var missingSeed = new GraphPlan<>("T", 1, true, main.steps(), main.recipes(), main.initialExact(), Map.of(),
                    Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            var unfunded = new GraphPlan<>("T", 1, true, main.steps(), main.recipes(), Map.of("seed", 1L), seeds,
                    Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            var valid = new GraphPlan<>("T", 1, true, main.steps(), main.recipes(), main.initialExact(), seeds,
                    Map.of(), GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
            var proposed = main.withAlternatives(List.of(targetSupply, wrongPreserve, missingSeed, unfunded, valid));
            inject(work, proposed);
            while (work.latest().plan() == null) check(!work.step(), "optional validation was not resumed");
            check(work.latest().plan().alternatives().isEmpty(), "unchecked alternatives escaped the live channel");
            try { work.result(); throw new AssertionError("unfinished alternatives were published"); }
            catch (IllegalStateException expected) {}
            if (stopAfterMain) {
                exhaust(budget);
                check(work.step(), "limit did not complete retained main handoff");
                var retained = work.result();
                verify(retained, GraphMode.ACYCLIC);
                check(retained.alternatives().isEmpty(), "unverified alternatives escaped through limited");
            } else {
                while (!work.step()) {}
                var result = work.result(); verify(result, GraphMode.ACYCLIC);
                check(result.alternatives().size() == 1, "invalid request/seed/physical alternative survived");
                var option = result.alternatives().get(0); verify(option, GraphMode.ACYCLIC);
                check(option.preserveSeeds() && option.seeds().equals(seeds), "alternative request seed scope changed");
                var limit = exhaust(budget);
                for (int export = 0; export < 2; export++) {
                    var retained = work.limited(limit); verify(retained, GraphMode.ACYCLIC);
                    check(retained.alternatives().size() == 1, "completed alternative archive lost at limit");
                    verify(retained.alternatives().get(0), GraphMode.ACYCLIC);
                }
            }
        } finally { allocation.discard(); work.close(); }
        check(budget.reservedBytes() == 0, "alternative validation retained workspace");
    }

    private static void primaryProofInterrupted() throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        var compiler = compiler();
        var work = new GraphPlanningWork<>(compiler, "T", 1, Map.of("raw", 1L), Set.of(), Map.of(),
                true, true, budget, GraphMode.ACYCLIC);
        var proposal = new GraphPlan<>("T", 1, true, new PlanStep.Batch("make", 1),
                Map.of("make", compiler.catalog().get(0)), Map.of("raw", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        try {
            inject(work, proposal);
            check(!work.step(), "production proof did not retain continuation");
            exhaust(budget);
            check(work.step(), "interrupted proof did not finish with restricted failure");
            var answer = work.result();
            check(answer.result() == GraphPlan.Result.INCOMPLETE_MODEL && answer.missingExact().isEmpty() &&
                    answer.patternTimes().isEmpty(), "incomplete production proof published a witness");
        } finally { work.close(); }
        check(budget.reservedBytes() == 0, "interrupted proof retained workspace");
    }

    public static void main(String[] args) throws Exception {
        for (var mode : GraphMode.values()) {
            incumbentBoundary(mode, true);
            incumbentBoundary(mode, false);
        }
        alternativeBoundary(false); alternativeBoundary(true); primaryProofInterrupted();
        System.out.println("PrimaryProductionRetentionTest passed");
    }
}
