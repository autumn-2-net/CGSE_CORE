// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

public final class ReusePhysicalReceiptTest {
    private static GraphRecipe<String> recipe(boolean returned, String binding) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        if (returned) slots.add(new GraphRecipe.Slot<>("T",1));
        slots.add(new GraphRecipe.Slot<>("R",1));
        return new GraphRecipe<>("P",binding,slots,Map.of("T",2L));
    }

    private static void run(String test) {
        boolean returned = test.startsWith("gross"), changed = test.startsWith("binding");
        boolean next = test.endsWith("Next");
        var old = recipe(returned, "old");
        var stock = returned ? Map.of("R",1L,"T",1L) : Map.of("R",1L);
        var input = new GraphPlan<>("T",2,false,new PlanStep.Batch("P",1),Map.of("P",old),
                stock,Map.of(),Map.of(),GraphPlan.Result.FEASIBLE,0,0);
        PlanVerifier.verify(input);
        // Request-local annotations must not be copied along with immutable topology.
        var previous = input.withAlternatives(List.of(input))
                .withRefillCycles(List.of(List.of(old)))
                .withSeedOptimality(new GraphPlan.SeedOptimality(0,0,true,true,false));
        var graph = previous.executionGraph();
        var lanes = previous.executionDependencies();
        var counts = previous.patternTimesExact();
        var compiler = new GraphCompiler<>(List.of(changed ? recipe(false, "new") : old));
        var budget = new PlanningBudget(0,1_000_000,1_000_000,8192,64L << 20, () -> false,System::nanoTime,next);
        var work = new GraphPlanningWork<>(compiler, "T", 2, stock, false, true, budget).reuseCandidate(previous);
        try {
            while (!work.step()) {}
            var plan = work.result();
            if (!plan.feasible()) throw new AssertionError("unpaid order");
            var retained = plan.knownPatternTimes();
            System.out.println(test + " sameGraph=" + (plan.executionGraph()==graph) +
                    " sameLanes=" + (plan.executionDependencies()==lanes) +
                    " net=" + plan.netProductionVerified() + " proof=" + plan.seedOptimality() +
                    " events=" + budget.diagnostics());
            PlanVerifier.verify(plan);
            if (changed) {
                if (!budget.diagnostics().contains("declined; reason=recipe_semantics") ||
                        plan.executionGraph()==graph || plan.executionDependencies()==lanes ||
                        !plan.recipes().get("P").binding().equals("new"))
                    throw new AssertionError("stale topology");
                return;
            }
            if (!budget.diagnostics().contains("accepted; recipes=1") || !plan.alternatives().isEmpty() ||
                    !plan.refillCycles().isEmpty() || plan.seedOptimality()!=null ||
                    plan.result()!=GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL)
                throw new AssertionError("wrong reuse provenance");
            if (plan.netProductionVerified()==returned)
                throw new AssertionError("gross production cannot establish net, net gain must be retained");
            if (plan.executionGraph()!=graph || plan.executionDependencies()!=lanes || !counts.equals(retained))
                throw new AssertionError("rebuilt execution indices");
        } finally {
            work.close();
            if (budget.reservedBytes()!=0 || compiler.cacheMetrics().activeSearches()!=0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        if (args.length==0) args = new String[]{"net", "gross", "binding", "netNext", "grossNext", "bindingNext"};
        for (String test : args) run(test);
    }
}
