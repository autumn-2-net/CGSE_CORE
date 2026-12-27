// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** The previous feasible catalyst policy must not win over a completed higher policy. */
public final class CatalystPositiveRetentionTest {
    static final PlanningBudget.Exhausted LIMIT = new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT);
    static final class Job implements AutoCloseable {
        final PlanningBudget budget;
        final List<GraphPlanningWork<String>> children = new ArrayList<>();
        final CatalystPlanningWork<String> owner;

        Job(boolean next) {
            var growth = new GraphRecipe<>("grow", "grow", List.of(
                    new GraphRecipe.Slot<>("C", 1), new GraphRecipe.Slot<>("R", 1)), Map.of("C", 2L));
            var compiler = new GraphCompiler<>(List.of(growth));
            budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20,
                    () -> false, System::nanoTime, next);
            owner = new CatalystPlanningWork<>(new CatalystPolicy(16, 10), budget, policy -> {
                var trial = new GraphPlanningWork<>(compiler, "C", 100, Map.of("C", 1L, "R", 105L),
                        true, true, budget).catalysts(policy);
                children.add(trial);
                return trial;
            });
        }

        GraphPlanningWork<String> refine() {
            while (children.size() < 3) if (owner.step()) throw new AssertionError("no refinement: " + budget.diagnostics());
            return children.get(2);
        }

        @Override public void close() {
            owner.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("unreleased catalyst bytes " + budget.reservedBytes());
        }
    }

    private static void paid(GraphPlan<String> plan, long seeds) {
        if (!plan.feasible() || !Objects.equals(plan.seeds().get("C"), seeds)
                || !plan.missingExact().isEmpty() || !Objects.equals(plan.patternTimes().get("grow"), 99L + seeds))
            throw new AssertionError("lost " + seeds + " paid seeds: " + plan.result() + " " + plan.seeds());
        PlanVerifier.verify(plan);
    }

    private static void probe(String test) {
        boolean next = test.endsWith("Next");
        String label = next ? test.substring(0, test.length() - 4) : test;
        try (var job = new Job(next)) {
            var child = job.refine();
            if (label.equals("control")) {
                while (!job.owner.step()) {}
                paid(job.owner.result(), 6);
                return;
            }
            if (label.equals("before")) {
                paid(job.owner.limited(LIMIT), 1);
                return;
            }
            int steps = 0;
            while (!child.step()) steps++;
            var witness = child.result();
            paid(witness, 6);
            var graph = witness.executionGraph();
            var deps = witness.executionDependencies();
            var counts = witness.knownPatternTimes();
            if (label.equals("cancel")) job.budget.cancel();
            GraphPlan<String> plan;
            if (label.equals("normal")) {
                while (!job.owner.step()) {}
                plan = job.owner.result();
            } else {
                plan = job.owner.limited(LIMIT);
            }
            if (label.equals("cancel")) throw new AssertionError("cancellation lost");
            System.out.println(test + " steps=" + steps + " satisfied=" + plan.seeds() +
                    " netProof=" + witness.netProductionVerified() + "->" + plan.netProductionVerified() +
                    " sameCounts=" + (counts == plan.knownPatternTimes()) +
                    " seedProof=" + witness.seedOptimality() + "->" + plan.seedOptimality());
            paid(plan, 6);
            if (plan.netProductionVerified() != witness.netProductionVerified() || plan.knownPatternTimes() != counts ||
                    plan.executionGraph() != graph || plan.executionDependencies() != deps)
                throw new AssertionError("lost physical certificate or execution index");
            if (!Objects.equals(plan.seedOptimality(), witness.seedOptimality()))
                throw new AssertionError("cross-trial seed proof changed");
        } catch (CancellationException cancelled) {
            if (!label.equals("cancel")) throw cancelled;
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"control", "before", "normal", "cut", "cancel",
                "controlNext", "beforeNext", "normalNext", "cutNext", "cancelNext"};
        for (String test : args) probe(test);
    }
}
