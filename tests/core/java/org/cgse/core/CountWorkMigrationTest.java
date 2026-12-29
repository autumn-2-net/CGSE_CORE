// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.Executors;

/** Lane selection uses raw branch service, including receipts produced on
 * a different worker. The coordinator rounds branch and feedback work once. */
public final class CountWorkMigrationTest {
    public static void main(String[] args) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, () -> 0L, true);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 64; i++) {
            stock.put("A" + i, 1L);
            recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                    List.of(new GraphRecipe.Slot<>("A" + i, 1)), Map.of("T", 1L)));
        }
        var worker = Executors.newSingleThreadExecutor();
        try (var model = RecipeCountModel.forProofs(new GraphCompiler<>(recipes), "T", 1,
                     stock, Map.of(), Set.of(), Set.of(), true, budget);
             var execution = CountExecution.deferred(model, budget)) {
            if (model.recipes.size() != 64) throw new AssertionError("model coverage");
            for (int[] regular : List.of(new int[]{2}, new int[]{15}, new int[]{5, 5, 5}, new int[]{24}))
                for (int[] delayed : List.of(new int[]{8}, new int[]{2, 2, 2, 2})) {
                    var service = new IntegerCountSearch.Service();
                    long before = budget.searchWork();
                    long ticks = 0;
                    try (var branch = new IntegerCountBranch<>(model, execution, "T", 1, stock, Map.of(),
                                 Set.of(), false, true, budget, 0, List.of());
                         var pool = new CountConflictPool(budget)) {
                        for (int lane = 0; lane < 2; lane++) {
                            branch.deferredVisit = lane == 1;
                            for (int scans : lane == 0 ? regular : delayed) {
                                worker.submit(() -> {
                                    // A stale worker clock must not enter the receipt.
                                    budget.operations(PlanningBudget.Operation.SCAN, 0, 37);
                                    branch.run(List.of(), List.of(), List.of(), null, () -> {
                                        budget.operations(PlanningBudget.Operation.SCAN, 0, scans);
                                        return true;
                                    });
                                }).get();
                                service.collect(branch);
                                ticks += (long) PlanningBudget.Operation.SCAN.ticks * scans;
                                service.collect(branch);
                                if (service.work() != PlanningBudget.units(ticks)) throw new AssertionError("receipt");
                            }
                        }
                        boolean expected = Arrays.stream(delayed).sum() <= Arrays.stream(regular).sum();
                        for (int n : new int[]{0, 64}) {
                            // All independent forbidden xi <= -1 are impossible for physical recipe counts.
                            for (int i = 0; i < n; i++)
                                branch.learnedChoices.add(new CountConflict(List.of(
                                        CountConflict.bound(i, BigInteger.ONE.negate(), false))));
                            long mark = budget.threadTicks();
                            branch.publishChoices(pool);
                            service.account(budget, mark);
                            long charged = budget.threadTicks() - mark;
                            if (n == 0 ? charged != 0 : charged <= 0 || charged >= (long) n * n)
                                throw new AssertionError("uncharged or quadratic sparse admission " + charged);
                            ticks += charged;
                            if (service.work() != PlanningBudget.units(ticks) || service.work() > budget.searchWork() - before + 1)
                                throw new AssertionError("lost coordinator work");
                            if (service.preferContinuation() != expected) throw new AssertionError("lane service");
                        }
                    }
                }
        } finally { worker.shutdownNow(); }
        if (budget.reservedBytes() != 0) throw new AssertionError("leak");
    }
}
