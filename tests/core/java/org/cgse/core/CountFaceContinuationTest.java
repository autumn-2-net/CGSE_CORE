// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

/** The original domain and a positive-only source trial share one paid window. */
public final class CountFaceContinuationTest {
    public static void main(String[] args) throws Exception {
        long local = run(false, false);
        check(run(true, false) == local, "Worker migration changed the source trial clock");
        run(false, true);
        System.out.println("CountFaceContinuationTest PASS");
    }

    // Each input has two paths. Sending 'left' units down the first path and
    // the rest down the other pays every token and both weighted totals.
    private static HistoricalFixtures.Fixture fixture() {
        var random = new Random(0);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var required = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 3; i++) {
            String raw = "raw" + i, token = "token" + i;
            long capacity = random.nextInt(300, 1000);
            long weight = random.nextInt(10_000, 100_000);
            long left = random.nextInt(1, (int) capacity);
            stock.put(raw, capacity);
            required.put(token, capacity);
            for (String side : List.of("left", "right")) {
                String a = side + i + "-0", b = side + i + "-1";
                recipes.add(HistoricalFixtures.r(a, Map.of(raw, 1L), Map.of(a, 1L)));
                recipes.add(HistoricalFixtures.r(b, Map.of(a, 1L), Map.of(b, 1L)));
                var outputs = new LinkedHashMap<String, Long>();
                outputs.put(token, 1L);
                outputs.put(side, weight);
                recipes.add(HistoricalFixtures.r(side + i, Map.of(b, 1L), outputs));
                required.merge(side, weight * (side.equals("left") ? left : capacity - left), Long::sum);
            }
        }
        recipes.add(HistoricalFixtures.r("assemble", required, Map.of("goal", 1L)));
        return new HistoricalFixtures.Fixture("side allocation", recipes, stock, "goal", 1, true);
    }

    private static long run(boolean migrate, boolean cancel) throws Exception {
        var f = fixture();
        var budget = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        var worker = Executors.newSingleThreadExecutor();
        try (var model = RecipeCountModel.create(new GraphCompiler<>(f.recipes()), f.target(), f.amount(), f.stock(),
                Map.of(), Set.of(), Set.of(), true, budget);
             var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, f.target(), f.amount(), f.stock(),
                     Map.of(), Set.of(), false, true, budget, 0, List.of())) {
            Runnable visit = () -> branch.run(128, List.of(), List.of(), List.of(), null, () -> false);
            while (branch.viewStage != IntegerCountBranch.AfterView.SOURCE_FACE) {
                check(branch.state == IntegerCountBranch.State.OPEN, "Missing original-domain turn");
                visit.run();
            }
            var face = branch.sourceFace;
            var views = branch.viewSearch;
            long before = views.work();
            if (cancel) {
                budget.cancel();
                try {
                    visit.run();
                    throw new AssertionError("Cancellation ignored");
                } catch (CancellationException expected) {
                    check(!branch.assumptionsClosed && !branch.proofContradiction, "Cancellation proved a contradiction");
                    return 0;
                }
            }
            int slices = 0;
            while (branch.viewStage == IntegerCountBranch.AfterView.SOURCE_FACE) {
                check(branch.state == IntegerCountBranch.State.OPEN, "Lost the borrowed turn");
                if (migrate && (++slices & 1) != 0) worker.submit(visit).get(10, TimeUnit.SECONDS);
                else visit.run();
            }
            check(views.work() > before && branch.viewSearch == views && branch.sourceFace == face,
                    "Unpaid view or rebuilt source trial");
            while (branch.state == IntegerCountBranch.State.OPEN) visit.run();
            check(branch.plan != null && !branch.proofContradiction, "Lost a funded allocation");
            HistoricalFixtures.delivery(f, branch.plan, false, true);
            return budget.searchTicks();
        } finally {
            worker.shutdownNow();
            check(budget.reservedBytes() == 0, "Leaked a suspended frontier");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
