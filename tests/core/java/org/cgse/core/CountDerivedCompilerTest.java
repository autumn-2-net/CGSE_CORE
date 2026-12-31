// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Recovery pays exactly one normal catalog build on first use, even after an interrupted writer. */
public final class CountDerivedCompilerTest {
    private static final List<GraphRecipe<String>> RECIPES = recipes();
    private static final List<GraphRecipe<String>> ORIGINAL = new GraphCompiler<>(RECIPES).catalog();

    public static void main(String[] args) {
        snapshotOwnership();
        var cache = new CountRecoveryTemplates<String>();
        var b = budget(4096, 4096, new AtomicBoolean());
        var reference = new CatalogIndex<>(RECIPES);
        while (!reference.step(b)) {}
        long required = b.compilationWork();
        CountRecoveryTemplates.Template<String> saved;
        try (var model = model(b)) {
            lookup(cache, model);
            lookup(cache, model);
            try (var writing = cache.prepare(model, RECIPES, RECIPES.subList(0, 4), Map.of())) {
                CountFrontierChecks.finish(b, 1, writing::step);
                saved = writing.result();
            }
            check(saved != null && cache.cacheMetrics().compilers().isEmpty(), "Premature child index");
            check(b.compilationWork() == required, "Saving a view built its index");
            model.graphMode = GraphMode.FULL;
            check(lookup(cache, model) == null, "Template crossed graph mode");
            model.graphMode = GraphMode.ACYCLIC;
            model.verificationRecipes = RECIPES;
            check(lookup(cache, model) == null, "Template crossed original binding scope");
        }
        check(b.reservedBytes() == 0, "Fixture leaked");
        for (String reason : List.of("space", "cancel", "work", "no-write"))
            interrupt(cache, saved, required, reason);
        concurrentBuilds(cache, saved, required);
        hitAndDistinctViews(cache, saved);
        System.out.println("Recovery catalog required " + required + " compilation units, reused with both order accounts spent");
    }

    private static void snapshotOwnership() {
        var b = budget(4096, 0, new AtomicBoolean());
        var mutable = new ArrayList<>(RECIPES);
        var index = new CatalogIndex<>(Collections.unmodifiableList(mutable));
        mutable.clear();
        CountFrontierChecks.finish(b, 1, () -> index.step(b));
        check(index.result().fixedRecipes().equals(RECIPES), "Untrusted list changed a pending index");
        var owned = FrozenRecipes.owned(new ArrayList<>(RECIPES));
        try (var model = model(b); var child = new CountDerivedCompiler<>(model, owned, null)) {
            CountFrontierChecks.finish(b, 1, child::step);
            check(child.result().fixedRecipes() == owned && FrozenRecipes.freeze(child.result().catalog()) == owned,
                    "The derived index copied an owned recipe order");
            try { owned.remove(0); throw new AssertionError("Mutable recipe order"); }
            catch (UnsupportedOperationException expected) {}
        }
        check(b.reservedBytes() == 0, "Snapshot fixture leaked");
    }

    private static void interrupt(CountRecoveryTemplates<String> cache, CountRecoveryTemplates.Template<String> saved,
                                  long required, String reason) {
        var stop = new AtomicBoolean();
        var b = budget(reason.equals("work") ? required - 1 : required, reason.equals("no-write") ? 0 : 4096, stop);
        try (var model = model(b);
             var child = new CountDerivedCompiler<>(model, saved.recipes, lookup(cache, model))) {
            check(!CountFrontierChecks.visit(b, 1, child::step) && b.compilationWork() == 1, "Held the whole catalog");
            long held = reason.equals("space") ? b.availableBytes() : 0;
            b.reserve(held);
            stop.set(reason.equals("cancel"));
            try (var guard = b.retained((bytes, pressure) -> { throw new AssertionError("Evicted a live request"); })) {
                CountFrontierChecks.finish(b, 1, child::step);
                if (reason.equals("space")) check(child.result() == null, "Ignored admission denial");
                else check(reason.equals("no-write") && child.result() != null && b.compilationWork() == required &&
                        b.cachePreparationWork() == 0, "A declined publication lost the current compiler");
            } catch (CancellationException expected) {
                check(reason.equals("cancel"), "Wrong cancellation");
            } catch (PlanningBudget.Exhausted expected) {
                check(reason.equals("work") && expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT,
                        "Unexpected compiler limit");
            } finally { b.release(held); }
        }
        check(b.reservedBytes() == 0 && cache.cacheMetrics().compilers().isEmpty(), "Published or leaked interrupted work");
    }

    private static void concurrentBuilds(CountRecoveryTemplates<String> cache,
                                         CountRecoveryTemplates.Template<String> saved, long required) {
        var left = budget(required, 32, new AtomicBoolean());
        var right = budget(required, 32, new AtomicBoolean());
        try (var a = model(left); var b = model(right);
             var first = new CountDerivedCompiler<>(a, saved.recipes, lookup(cache, a));
             var second = new CountDerivedCompiler<>(b, saved.recipes, lookup(cache, b))) {
            check(!CountFrontierChecks.visit(left, 1, first::step) && !CountFrontierChecks.visit(right, 1, second::step),
                    "An unfinished index escaped");
            CountFrontierChecks.finish(right, 1, second::step);
            CountFrontierChecks.finish(left, 1, first::step);
            check(left.compilationWork() == required && right.compilationWork() == required &&
                    first.result() != second.result() && saved.compiler(saved.recipes) == second.result() &&
                    cache.cacheMetrics().compilers().size() == 1, "Late writer replaced the first complete publication");
            check(first.result().producers("target").equals(RECIPES) && second.result().producers("x64").size() == 1 &&
                    second.result().mode() == GraphMode.ACYCLIC && second.result().verificationCatalog() == ORIGINAL &&
                    second.result().verificationProducerIndexAvailable(),
                    "Changed physical producers, source order or verification scope");
        }
        check(left.reservedBytes() == 0 && right.reservedBytes() == 0, "Concurrent handoff leaked");
    }

    private static void hitAndDistinctViews(CountRecoveryTemplates<String> cache,
                                            CountRecoveryTemplates.Template<String> saved) {
        var b = budget(4096, 0, new AtomicBoolean());
        try (var model = model(b);
             var shortView = new CountDerivedCompiler<>(model, saved.retained, lookup(cache, model))) {
            CountFrontierChecks.finish(b, 1, shortView::step);
            check(shortView.result().producers("target").size() == 4 && b.compilationWork() > 0,
                    "Retained view borrowed a full compiler");
            b.compilationCharge(b.remainingCompilationWork());
            b.charge(b.remainingWork());
            long room = b.availableBytes();
            b.reserve(room);
            long before = b.threadTicks(), service = b.serviceTicks();
            try (var hit = new CountDerivedCompiler<>(model, saved.recipes, lookup(cache, model))) {
                check(hit.step() && hit.result() == saved.compiler(saved.recipes) && b.threadTicks() == before &&
                        b.serviceTicks() > service && b.cachePreparationWork() == 0, "Hit required order or writer work");
                long completed = b.serviceTicks();
                check(hit.step() && b.serviceTicks() == completed, "Recharged completed index");
            } finally { b.release(room); }
        }
        check(b.reservedBytes() == 0, "Cached handoff leaked");
    }

    private static CountRecoveryTemplates.Template<String> lookup(CountRecoveryTemplates<String> cache,
                                                                  RecipeCountModel<String> model) {
        var cursor = cache.match(model);
        CountFrontierChecks.finish(model.budget, 1, cursor::step);
        return cursor.result();
    }

    private static RecipeCountModel<String> model(PlanningBudget budget) {
        var model = RecipeCountModel.forShell(RECIPES, Map.of("target", BigInteger.ONE), Map.of(), Set.of(), budget);
        model.graphMode = GraphMode.ACYCLIC;
        model.verificationRecipes = ORIGINAL;
        return model;
    }

    private static List<GraphRecipe<String>> recipes() {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 32; i++) {
            var outputs = new LinkedHashMap<String, Long>();
            outputs.put("target", 1L);
            if (i == 0) for (int k = 0; k < 65; k++) outputs.put("x" + k, 1L);
            recipes.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>("ore", i + 1)), outputs));
        }
        return List.copyOf(recipes);
    }

    private static PlanningBudget budget(long compilation, long preparation, AtomicBoolean stop) {
        return new PlanningBudget(0, 100_000, compilation, preparation, 4L << 20, stop::get, System::nanoTime);
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
