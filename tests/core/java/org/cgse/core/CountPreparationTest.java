// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** A single conserved token cannot satisfy the final joint consumption.
 * Observe the first model only, without relying on an infeasibility result. */
public final class CountPreparationTest {
    private static final int N = 32;
    private static final Map<String, Long> STOCK = Map.of("p0", 1L, "F", (long) N);

    public static void main(String[] args) {
        for (int warm = 0; warm <= 2; warm++) {
            registered(warm);
            graph(warm);
        }
    }

    private static GraphRecipe.Slot<String> take(String key) { return new GraphRecipe.Slot<>(key, 1); }

    private static GraphCompiler<String> graphWith(int warm) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < N; i++)
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(take("p" + i), take("F")),
                    Map.of("p" + ((i + 1) % N), 1L)));
        recipes.add(new GraphRecipe<>("end", "end", List.of(take("p0"), take("p1")), Map.of("goal", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        for (int i = 0; i < warm; i++) {
            var b = new PlanningBudget(0, 8192, () -> false);
            try (var model = RecipeCountModel.create(compiler, "goal", 1, STOCK, Map.of(), Set.of(), Set.of(), true, b)) {
                check(model != null, "No preheat");
            }
            check(b.reservedBytes() == 0, "Preheat leaked");
        }
        return compiler;
    }

    private static PlanningBudget budget() {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        b.enableMetrics();
        b.enableAlgorithmMetrics();
        return b;
    }

    private static void registered(int warm) {
        var compiler = graphWith(warm);
        var b = budget();
        try (var proofs = new OrderProofs<String>(null, b);
             var search = new IntegerCountSearch<>(compiler, "goal", 1, STOCK, Map.of(), Set.of(), Set.of(),
                     false, true, b, 0, proofs)) {
            check(!search.admitted() && b.peakBytes() == 0 && b.serviceTicks() == 0, "Registration ran the search");
            check(!CountFrontierChecks.visit(b, 1, search::step), "No suspended model");
            check(!search.admitted() && proofs.model == null && !search.confirmedInfeasible() &&
                    search.confirmedPlan() == null, "Partial model published");
            b.cancel();
            try {
                search.step();
                throw new AssertionError("Cancellation ignored");
            } catch (CancellationException expected) {
                check(proofs.model == null && search.result() == null && !search.infeasible(), "Cancelled conclusion");
            }
        }
        check(b.reservedBytes() == 0, "Unfinished preparation leaked");
    }

    private static void graph(int warm) {
        var b = budget();
        // Isolate the ordinary count owner so an earlier projection cannot
        // supply this order with its own previously paid closure or tree.
        b.disableAlgorithms(Set.of("graph.stock_view", "graph.count_proposals", "graph.allocation", "graph.stock_supply"));
        var work = new GraphPlanner<>(graphWith(warm)).begin("goal", 1, STOCK, false, true, b).missingPreview(false);
        try {
            while (!b.diagnostics().contains("integer_counts@"))
                check(!work.step(), "Missing count registration");
            var context = new PlanningCostTrace.Context(PlanningCostTrace.Origin.INTEGER_COUNTS,
                    PlanningCostTrace.Stage.PREPARE);
            var start = b.pipelineMetrics().costs().get(context);
            check(start == null || start.searchTicks() + start.compilationTicks() == 0, "Preparation before service");
            long paid = 0;
            int visits = 0;
            while (!b.algorithmMetrics().algorithms().containsKey("count_tree")) {
                check(!work.step(), "No count tree");
                var current = b.pipelineMetrics().costs().get(context);
                if (current == null) continue;
                long total = current.searchTicks() + current.compilationTicks();
                if (total != paid) visits++;
                check(total - paid < N * PlanningBudget.WORK_SCALE, "Full sweep in a single visit");
                paid = total;
            }
            var prep = b.pipelineMetrics().costs().get(context);
            var service = b.algorithmMetrics().algorithms().get("graph.counts");
            long search = (warm == 2 ? 2L*N + 3 : 4L*(N + 1)) * PlanningBudget.WORK_SCALE;
            long compile = warm == 0 ? (2L*N + 3) * PlanningBudget.WORK_SCALE +
                    (2L*N + 2) * PlanningBudget.Operation.SCAN.ticks : 0;
            check(service != null && visits > 1 && prep.searchTicks() == search && prep.compilationTicks() == compile &&
                    service.searchTicks() >= search && service.compilationTicks() == compile,
                    "Missing or wrong owner for count preparation " + prep + " " + service);
            check(b.cachePreparationWork() == 0 && b.cacheAccessWork() > 0, "Unrequested cache preparation");
        } finally { work.close(); }
        check(b.reservedBytes() == 0, "Retired model leaked");
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
