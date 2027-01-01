// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** A one-shot count producer cannot rediscover a discarded physical schedule. */
public final class CountDispatchHandoffTest {
    public static void main(String[] args) {
        for (long quantum : new long[]{17, 16384}) {
            run(quantum, true, false);
            run(quantum, false, false);
        }
        run(17, true, true);
    }

    private static void run(long quantum, boolean funded, boolean cancel) {
        int actions = 160, shared = 32;
        var budget = new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime);
        var stock = new LinkedHashMap<String, Long>();
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int r = 0; r < shared; r++) stock.put("stock" + r, (long) actions);
        for (int i = 0; i < actions; i++) {
            String token = "token" + i;
            if (funded || i + 1 != actions) stock.put(token, 1L);
            var inputs = new ArrayList<GraphRecipe.Slot<String>>();
            inputs.add(new GraphRecipe.Slot<>(token, 1L, 0));
            for (int r = 0; r < shared; r++) inputs.add(new GraphRecipe.Slot<>("stock" + r, 1L, r + 1));
            recipes.add(new GraphRecipe<>("make" + i, "make" + i, inputs, Map.of("product", 1L)));
        }
        // There is room to finish the current order, but no permission to cache
        // detached speculative schedules. The producer yields after one point.
        long other = 17L << 20;
        budget.reserve(other);
        try (var model = RecipeCountModel.create(new GraphCompiler<>(recipes), "product", actions, stock,
                Map.of(), Set.of(), Set.of(), true, budget);
             var execution = new CountExecution<>(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "product", actions, stock,
                     Map.of(), Set.of(), false, true, budget, 0, List.of())) {
            var selected = new BigInteger[model.recipes.size()];
            Arrays.fill(selected, BigInteger.ONE);
            branch.scheduledCandidate(new CountSchedule<>(model, selected, budget).retainWitnessForAssembly());
            var queue = new AnytimeQueue(budget);
            queue.add(branch, quantum * PlanningBudget.WORK_SCALE, 0);
            long start = budget.searchWork();
            boolean cancelled = false;
            try {
                while (branch.state == IntegerCountBranch.State.OPEN) {
                    try (var visit = queue.select().begin()) {
                        branch.run(List.of(), List.of(), List.of(), null, () -> false);
                    }
                    if (cancel && budget.searchWork() - start >= 4096) budget.cancel();
                }
            } catch (CancellationException expected) {
                cancelled = true;
            }
            if (cancel != cancelled) throw new AssertionError("cancellation");
            if (cancel || !funded) {
                if (branch.plan != null || branch.state == IntegerCountBranch.State.DEAD)
                    throw new AssertionError("incomplete point escaped its scope");
                // An autonomous lift supplies positive evidence only.
                if (!branch.learnedChoices.isEmpty() || branch.proofContradiction)
                    throw new AssertionError("Local schedule escaped its scope");
            } else {
                if (branch.state != IntegerCountBranch.State.FOUND || branch.plan == null || !branch.plan.status().executable())
                    throw new AssertionError("lost first scan at " + quantum + " / " + branch.state);
                if (!branch.plan.initial().equals(stock) || branch.plan.patternTimesExact().size() != actions)
                    throw new AssertionError("stock or counts");
                PlanVerifier.verify(branch.plan);
                PlanVerifier.verifyRuntimeInventory(branch.plan);
            }
        } finally {
            budget.release(other);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("unreleased schedule");
    }
}
