// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import static java.math.BigInteger.ONE;

/** Deterministic projections remain candidate-only across movement, scarcity and cancellation. */
public final class CountShellProjectionTest {
    static CountShellCompilation<String> compile(RecipeCountModel<String> model, String target) {
        var shell = CountShellCompilation.create(model, target);
        try {
            while (!shell.step()) {}
            return shell;
        } catch (RuntimeException | Error failure) {
            shell.close();
            throw failure;
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean reverse : new boolean[]{false, true}) {
            transfer(reverse, false);
            transfer(reverse, true);
        }
        cancellation();
    }

    private static void transfer(boolean reverse, boolean refuseGrowth) throws Exception {
        int depth = 22;
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < depth; i++) {
            String id = "step" + i;
            recipes.put(id, HistoricalFixtures.r(id, Map.of("x" + i, 1L << 55), Map.of("x" + (i + 1), 1L)));
        }
        String goal = "x" + depth;
        var order = new ArrayList<>(recipes.values());
        if (reverse) Collections.reverse(order);
        BigInteger required = ONE.shiftLeft(55 * depth);
        var stock = PlanningInventory.exactSnapshot(Map.of("x0", required));
        var budget = new PlanningBudget(0, 50_000, 8L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forShell(order, Map.of(goal, ONE), stock, Set.of(), budget);
             var shell = CountShellCompilation.create(model, goal)) {
            long pressure = refuseGrowth ? budget.availableBytes() : 0;
            budget.reserve(pressure);
            try {
                var task = new FutureTask<Boolean>(() -> {
                    for (int i = 0; i < depth; i++) if (shell.step()) return false;
                    return true;
                });
                new Thread(task, "suffix-index").start();
                if (!task.get()) throw new AssertionError("Expected an unfinished projection");
                long paid = budget.searchWork();
                while (!shell.step()) {}
                if (budget.searchWork() <= paid) throw new AssertionError("Unpaid continuation");
                if (refuseGrowth) {
                    if (shell.targetPeeled()) throw new AssertionError("Partially funded projection became usable");
                    return;
                }
                var lifted = shell.restoreAndCheck(model, new BigInteger[0]);
                if (!shell.targetPeeled() || lifted == null || shell.peeled() != depth)
                    throw new AssertionError("Lost wide suffix");
                var word = shell.lift(model, new PlanStep.Sequence(List.of()));
                var replay = HistoricalFixtures.summary(word, recipes);
                if (!required.equals(replay.need().get("x0")) || !ONE.equals(replay.delta().get(goal)))
                    throw new AssertionError("Incorrect restored amount");
                replay.need().forEach((key, amount) -> {
                    if (!key.equals("x0") && amount.signum() > 0) throw new AssertionError("Borrowed intermediate");
                });
            } finally {
                budget.release(pressure);
            }
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked projection");
        }
    }

    private static void cancellation() {
        var recipes = List.of(HistoricalFixtures.r("one", Map.of("raw", 1L), Map.of("goal", 1L)));
        var budget = new PlanningBudget(0, 1024, 8L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forShell(recipes, Map.of("goal", ONE), Map.of("raw", 1L), Set.of(), budget);
             var shell = CountShellCompilation.create(model, "goal")) {
            if (shell.step()) throw new AssertionError("Expected an indexing visit");
            budget.cancel();
            try { shell.step(); throw new AssertionError("Ignored cancellation"); }
            catch (CancellationException expected) {}
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked cancelled projection");
    }
}
