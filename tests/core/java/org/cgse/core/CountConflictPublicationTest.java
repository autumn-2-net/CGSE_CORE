// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Publish through the same branch outbox used by serial and stolen visits. */
public final class CountConflictPublicationTest {
    private static final int SOURCES = 257;

    public static void main(String[] args) {
        for (int mode : new int[]{0, 2}) for (boolean refuse : new boolean[]{false, true})
            repeatedYields(mode, refuse);
    }

    private static void repeatedYields(int mode, boolean refuse) {
        var cancel = new AtomicBoolean();
        var budget = new PlanningBudget(0, 20_000_000, 64L << 20, cancel::get, System::nanoTime);
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        var batch = new ArrayList<CountConflict>();
        for (int i = 0; i < SOURCES; i++) {
            String raw = "raw" + i;
            stock.put(raw, 1L);
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(raw, 1)), Map.of("goal", 1L)));
            // Every xi >= 2 is impossible with the single unit of exclusive raw stock.
            batch.add(new CountConflict(List.of(CountConflict.bound(i, BigInteger.TWO, true))));
        }
        try (var model = RecipeCountModel.forProofs(new GraphCompiler<>(recipes), "goal", 1,
                     stock, Map.of(), Set.of(), Set.of(), true, budget);
             var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "goal", 1,
                     stock, Map.of(), Set.of(), false, true, budget, 0, List.of());
             var pool = new CountConflictPool(budget)) {
            branch.auxiliaryMode = mode;
            branch.learnedChoices.addAll(batch);
            cancel.set(true);
            try {
                branch.publishChoices(pool);
                throw new AssertionError("cancellation ignored");
            } catch (CancellationException expected) { cancel.set(false); }
            check(branch.learnedChoices.size() == SOURCES, "interrupted publication marked complete");
            long held = refuse ? budget.availableBytes() : 0;
            budget.reserve(held);
            try { branch.publishChoices(pool); }
            finally { budget.release(held); }
            if (mode == 0 && !refuse) {
                check(pool.snapshot().equals(batch), "independent facts missing");
                long need = budget.availableBytes() + 1;
                try (var pressure = budget.retained(pool)) { budget.reserve(need); }
                budget.release(need);
                check(pool.snapshot().size() == SOURCES - 1, "one-byte shortage discarded unrelated facts");
            } else check(pool.isEmpty(), "refused/auxiliary publication escaped");
            long paid = budget.searchWork(), revision = pool.revision();
            var previous = pool.snapshot();
            for (int i = 0; i < 100; i++) branch.publishChoices(pool);
            check(revision == pool.revision() && budget.searchWork() == paid && pool.snapshot().equals(previous),
                    "unchanged publication repeated work or reinserted discarded facts");
            check(branch.learnedChoices.isEmpty(), "stale outbox");
            if (mode == 0) {
                var next = batch.stream().filter(c -> !previous.contains(c)).findFirst().orElseThrow();
                branch.learnedChoices.add(next);
                branch.publishChoices(pool);
                check(pool.snapshot().contains(next), "new proof remained suppressed");
            }
        }
        check(budget.reservedBytes() == 0, "publication lifetime leaked");
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
