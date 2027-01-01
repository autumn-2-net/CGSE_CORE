// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A competing ready task must not wait for a whole catalog or every exit of one seam. */
public final class CountMacroTurnTest {
    public static void main(String[] args) {
        for (boolean aliases : List.of(true, false)) {
            var recipes = new ArrayList<GraphRecipe<String>>();
            recipes.add(one("input", "raw", Map.of("shared", 1L)));
            int exits = aliases ? 2050 : 512;
            for (int i = 0; i < exits; i++) recipes.add(one("out" + i, "shared", aliases ?
                    Map.of("product", 1L) : Map.of("product", 1L, "waste" + i, 1L)));
            var compiler = new GraphCompiler<>(recipes);
            run(compiler, recipes, false, true);
            run(compiler, recipes, false, false);
            run(compiler, recipes, true, false);
        }
    }

    private static void run(GraphCompiler<String> compiler, List<GraphRecipe<String>> rules,
                            boolean warm, boolean cancel) {
        var stopped = new AtomicBoolean();
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 32L << 20, stopped::get, System::nanoTime);
        var stock = Map.of("raw", 1L);
        try (var model = RecipeCountModel.create(compiler, "product", 1, stock, Map.of(), Set.of(), Set.of(), false, budget);
             var execution = CountExecution.deferred(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "product", 1, stock, Map.of(), Set.of(),
                     false, true, budget, 0, List.of());
             var recovery = new CountRecovery<>(branch)) {
            var queue = new AnytimeQueue(budget);
            var compilerTask = queue.add("recovery");
            queue.add("peer");
            long mark = budget.searchWork();
            try {
                var ticket = queue.select();
                if (ticket != compilerTask) throw new AssertionError();
                try (var ignored = ticket.begin()) {
                    if (recovery.step()) throw new AssertionError("No recovery");
                }
                if (budget.searchWork() - mark >= rules.size())
                    throw new AssertionError("Held the first lease through the entire catalog");
                var peer = queue.select();
                if (peer == compilerTask) throw new AssertionError("A ready peer missed its turn");
                try (var ignored = peer.begin()) { budget.charge(1); }
            } finally {
                queue.finish();
            }
            if (cancel) stopped.set(true);
            try {
                while (!recovery.step()) {}
                if (cancel) throw new AssertionError("Ignored cancellation during compilation");
            } catch (CancellationException expected) {
                if (!cancel) throw expected;
                return;
            }
            var result = recovery.witness();
            var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
            for (var recipe : rules) bindings.put(recipe.id(), recipe);
            var summary = GraphFixtureRegression.summary(result, bindings, new IdentityHashMap<>());
            if (summary.need().get("raw").intValueExact() != 1 || summary.delta().get("product").intValueExact() != 1)
                throw new AssertionError("Invalid lifted word");
            if (warm && compiler.recoveryTemplates.cacheMetrics().entry().hits() == 0)
                throw new AssertionError("Warm case did not hit the template");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Pass leak: " + budget.reservedBytes());
        }
    }

    private static GraphRecipe<String> one(String id, String from, Map<String, Long> to) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1)), to);
    }
}
