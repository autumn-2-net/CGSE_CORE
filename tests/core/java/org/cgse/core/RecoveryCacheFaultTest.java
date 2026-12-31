// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

/** Optional macro caching cannot suppress a valid cold contraction or a genuine stop. */
public final class RecoveryCacheFaultTest {
    private static final class Boundary {
        PlanningBudget writing;
        RuntimeException failure;

        @Override public boolean equals(Object other) {
            if (!(other instanceof Boundary key)) return false;
            if (key != this && (failure != null || key.failure != null))
                throw failure != null ? failure : key.failure;
            return true;
        }

        @Override public int hashCode() {
            if (writing != null && writing.cachePreparationWork() > 0) {
                writing = null;
                throw failure;
            }
            return 31;
        }
    }

    public static void main(String[] args) {
        for (boolean stop : new boolean[] {false, true}) {
            lookupFailure(stop);
            writerFailure(stop);
        }
        stoppedLookup();
        unopened();
        opened();
    }

    private static RuntimeException signal(boolean stop) {
        return stop ? new CompletionException(new CancellationException()) : new IllegalStateException("old scope");
    }

    private static void stoppedLookup() {
        var cache = new CountRecoveryTemplates<Object>();
        var b = budget();
        var old = new Boundary();
        var rows = recipes("out");
        try (var source = RecipeCountModel.forShell(rows, Map.of("out", BigInteger.ONE), Map.of(), Set.of(old), b);
             var fresh = RecipeCountModel.forShell(rows, Map.of("out", BigInteger.ONE), Map.of(), Set.of(new Boundary()), b)) {
            prime(cache, source); prime(cache, source);
            try (var writing = cache.prepare(source, rows, rows, Map.of())) {
                CountFrontierChecks.finish(b, 1, writing::step);
                check(writing.result() != null, "Missing cancelled-read fixture");
            }
            var lookup = cache.match(fresh);
            old.failure = signal(true);
            try { CountFrontierChecks.finish(b, 1, lookup::step); throw new AssertionError("Ignored read stop"); }
            catch (CancellationException expected) {}
            old.failure = null;
            CountFrontierChecks.finish(b, 1, lookup::step);
            check(lookup.result() == null && cache.cacheMetrics().entry().hits() == 0,
                    "Retried lookup skipped a key whose comparison had been interrupted");
        }
        check(b.reservedBytes() == 0, "Cancelled read leaked");
    }

    private static void lookupFailure(boolean stop) {
        var cache = new CountRecoveryTemplates<Object>();
        var recipes = recipes("out");
        var old = new Boundary();
        var b = budget();
        try (var source = RecipeCountModel.forShell(recipes, Map.of("out", BigInteger.ONE), Map.of(), Set.of(old), b)) {
            prime(cache, source);
            source.recoveryTemplates = cache;
            try (var first = contract(source)) {
                check(first.bodies().size() == 1 && cache.cacheMetrics().entry().entries() == 1, "No template");
            }
        }
        old.failure = signal(stop);
        long misses = cache.cacheMetrics().entry().misses();
        long cold = compile(recipes, null, new Boundary(), false);
        long warm = compile(recipes, cache, new Boundary(), stop);
        if (!stop) check(warm == cold && cache.cacheMetrics().entry().misses() == misses + 1,
                "Broken boundary cost order work or counted repeated misses");
        check(b.reservedBytes() == 0, "Old scope leaked");
    }

    private static long compile(List<GraphRecipe<Object>> recipes, CountRecoveryTemplates<Object> cache,
                                Boundary key, boolean stop) {
        var b = budget();
        try (var model = RecipeCountModel.forShell(recipes, Map.of("out", BigInteger.ONE), Map.of(), Set.of(key), b)) {
            model.recoveryTemplates = cache;
            long work = b.threadTicks();
            try (var compile = contract(model)) {
                check(!stop && compile.bodies().size() == 1, "Lost cold contraction or swallowed cancellation");
            } catch (CancellationException expected) { check(stop, "Unexpected read stop"); }
            return b.threadTicks() - work;
        } finally { check(b.reservedBytes() == 0, "Fresh scope leaked"); }
    }

    private static void writerFailure(boolean stop) {
        var b = budget();
        var cache = new CountRecoveryTemplates<Object>();
        var key = new Boundary();
        try (var model = RecipeCountModel.forShell(recipes(key), Map.of(key, BigInteger.ONE), Map.of(), Set.of(), b)) {
            prime(cache, model);
            model.recoveryTemplates = cache;
            key.failure = signal(stop);
            key.writing = b;
            try (var compile = contract(model)) {
                check(!stop && compile.bodies().size() == 1, "Rejected write lost the macro or swallowed cancellation");
            } catch (CancellationException expected) { check(stop, "Unexpected write stop"); }
            check(key.writing == null && cache.cacheMetrics().entry().entries() == 0 &&
                    cache.cacheMetrics().preparation().entries() == 0, "Published broken template");
            key.failure = null;
            try (var retry = contract(model)) {
                check(cache.cacheMetrics().entry().entries() == 1, "Rejected writer blocked retry");
            }
        }
        check(b.reservedBytes() == 0, "Writer leaked");
    }

    private static void unopened() {
        var b = budget();
        var cache = new CountRecoveryTemplates<Object>();
        try (var model = RecipeCountModel.forShell(recipes("out"), Map.of("out", BigInteger.ONE), Map.of(), Set.of(), b)) {
            prime(cache, model);
            model.recoveryTemplates = cache;
            try (var compile = contract(model)) {
                var bodies = compile.bodies();
                check(compile.openInterfaces(), "No opening pass");
                CountFrontierChecks.finish(b, 1, compile::step);
                check(compile.view() == CountMacroCompilation.View.UNAVAILABLE && bodies == compile.bodies(),
                        "A read-only opening pass copied the shared expansion");
            }
        }
        check(b.reservedBytes() == 0, "Opening leaked");
    }

    private static void opened() {
        var b = budget();
        var cache = new CountRecoveryTemplates<Object>();
        var recipes = new ArrayList<>(recipes("seam"));
        recipes.add(new GraphRecipe<>("return", "return", List.of(new GraphRecipe.Slot<>("seam", 1)),
                Map.of("ore", 1L, "out", 1L)));
        try (var model = RecipeCountModel.forShell(recipes, Map.of("out", BigInteger.ONE, "seam", BigInteger.ONE),
                Map.of(), Set.of("ore"), b)) {
            prime(cache, model);
            model.recoveryTemplates = cache;
            try (var compile = contract(model); var sibling = contract(model)) {
                var bodies = sibling.bodies();
                check(compile.bodies() == bodies && bodies.size() == 1 && compile.openInterfaces(), "No shared body");
                CountFrontierChecks.finish(b, 1, compile::step);
                check(compile.view() == CountMacroCompilation.View.EXTENDED && compile.bodies().size() > 1 &&
                        sibling.bodies().size() == 1 && bodies == sibling.bodies(),
                        "Opening changed the shared template");
            }
        }
        check(b.reservedBytes() == 0, "Extended view leaked");
    }

    private static void prime(CountRecoveryTemplates<Object> cache, RecipeCountModel<Object> model) {
        var cursor = cache.match(model);
        while (!cursor.step()) {}
    }

    private static CountMacroCompilation<Object> contract(RecipeCountModel<Object> model) {
        var compile = new CountMacroCompilation<>(model, model.budget);
        try {
            CountFrontierChecks.finish(model.budget, 1, compile::step);
            check(compile.view() == CountMacroCompilation.View.CONTRACTED, "Missing contraction");
            return compile;
        } catch (RuntimeException | Error failure) {
            compile.close();
            throw failure;
        }
    }

    private static List<GraphRecipe<Object>> recipes(Object goal) {
        return List.of(new GraphRecipe<>("first", "first", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("mid", 1L)),
                new GraphRecipe<>("exit", "exit", List.of(new GraphRecipe.Slot<>("mid", 1)), Map.of(goal, 1L)));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 4096, 4096, 512, 1L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
