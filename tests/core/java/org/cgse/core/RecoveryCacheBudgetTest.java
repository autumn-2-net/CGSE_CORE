// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.*;

/** Completed macro copies use cache quotas; source matching never blocks the catalog monitor. */
public final class RecoveryCacheBudgetTest {
    private static final List<GraphRecipe<String>> RECIPES = List.of(recipe("a", "ore", "mid"), recipe("b", "mid", "out"));
    private static final List<GraphRecipe<String>> MACROS = List.of(recipe("macro", "ore", "out"));
    private static final Map<String, PlanStep> BODIES = Map.of("macro", new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1))));

    public static void main(String[] args) throws Exception {
        accounts();
        preparationTurns();
        sharedClosure();
        matchingTurns();
        missAtTurnBoundary();
        scopes();
        boundaries();
        for (boolean remembering : new boolean[]{true, false}) concurrency(remembering);
        evictedSnapshot();
        System.out.println("Recovery cache: independent admission, full-source identities, stock/quantity boundaries, concurrent preparation and matching passed");
    }

    private static CountRecoveryTemplates.Template<String> lookup(CountRecoveryTemplates<String> cache,
                                                                     RecipeCountModel<String> model) {
        var cursor = cache.match(model);
        while (!cursor.step()) {}
        return cursor.result();
    }

    private static CountRecoveryTemplates.Template<String> save(CountRecoveryTemplates<String> cache,
            RecipeCountModel<String> model, List<GraphRecipe<String>> all, List<GraphRecipe<String>> retained,
            Map<String, PlanStep> bodies) {
        try (var writing = cache.prepare(model, all, retained, bodies)) {
            while (!writing.step()) {}
            return writing.result();
        }
    }

    private static void accounts() {
        for (int mode = 0; mode < 3; mode++) {
            var cache = new CountRecoveryTemplates<String>(); var b = budget();
            try (var model = model(RECIPES, 1, 1, Set.of(), b)) {
                lookup(cache, model); lookup(cache, model); b.threadWork(); b.threadSearchWork();
                long modelBytes = b.reservedBytes();
                if (mode == 1) { b.charge(b.remainingWork()); b.reserve(b.availableBytes()); }
                if (mode == 2) b.tryCacheScan((int) PlanningBudget.CACHE_PREPARATION_WORK * 4);
                long nodes = b.nodes(), local = b.threadWork(), search = b.threadSearchWork(), memory = b.reservedBytes(), peak = b.peakBytes();
                var template = save(cache, model, MACROS, MACROS, BODIES);
                System.out.println("recovery preparation mode=" + mode + "; solver_delta=" + (b.nodes() - nodes) +
                        "; cache=" + b.cachePreparationWork() + "; peak_delta=" + (b.peakBytes() - peak));
                check((template != null) == (mode != 2), "Wrong independent recovery admission");
                check(b.nodes() == nodes && b.threadWork() == local && b.threadSearchWork() == search &&
                        b.reservedBytes() == memory && b.peakBytes() == peak, "Saving recovery template charged solver accounts");
                if (mode == 1) b.release(memory - modelBytes);
                if (template != null) check(template.recipes == template.retained && cache.cacheMetrics().compilers().isEmpty(),
                        "Retention compiled unrequested catalog views");
            }
            check(b.reservedBytes() == 0, "Preparation fixture leaked");
            try (var fresh = model(RECIPES, 7, 7, Set.of(), budget())) {
                if (mode == 2) check(save(cache, fresh, MACROS, MACROS, BODIES) != null, "Quota refusal prevented retry");
                long before = fresh.budget.threadTicks(), access = fresh.budget.serviceTicks();
                check(lookup(cache, fresh) != null && fresh.budget.threadTicks() == before &&
                        fresh.budget.serviceTicks() > access && fresh.budget.cacheAccessWork() > 0,
                        "Source matching must use service time without using order work");
            }
        }
    }

    private static void preparationTurns() {
        int width = 256;
        var b = budget();
        var cache = new CountRecoveryTemplates<String>();
        var macros = new ArrayList<GraphRecipe<String>>();
        var bodies = new LinkedHashMap<String, PlanStep>();
        var external = new LinkedHashSet<String>();
        var goals = new LinkedHashMap<String, BigInteger>();
        for (int i = 0; i < width; i++) {
            macros.add(recipe("macro" + i, "ore", "g" + i));
            bodies.put("macro" + i, new PlanStep.Batch("b", 1));
            external.add("s" + i);
            goals.put("g" + i, BigInteger.ONE);
        }
        var retained = new ArrayList<>(macros.subList(0, width / 2));
        goals.put("unused", BigInteger.ZERO);
        try (var model = RecipeCountModel.forShell(RECIPES, goals, Map.of(), external, b)) {
            lookup(cache, model); lookup(cache, model);
            b.charge(b.remainingWork());
            long order = b.threadTicks(), bytes = b.reservedBytes();
            try (var interrupted = cache.prepare(model, macros, retained, bodies)) {
                check(!CountFrontierChecks.visit(b, 1, interrupted::step), "Unsliced recovery writer");
                try { interrupted.result(); throw new AssertionError("Incomplete template escaped"); }
                catch (IllegalStateException expected) {}
                long before = b.serviceTicks();
                check(save(cache, model, macros, retained, bodies) == null && b.serviceTicks() == before &&
                        cache.cacheMetrics().preparation().entries() == 1 && lookup(cache, model) == null,
                        "Contender stole a live preparation or matched partial data");
            }
            check(cache.cacheMetrics().preparation().entries() == 0, "Closed preparation blocked retry");
            try (var retry = cache.prepare(model, macros, retained, bodies)) {
                long start = b.serviceTicks();
                while (true) {
                    long mark = b.serviceTicks();
                    boolean finished = CountFrontierChecks.visit(b, 1, retry::step);
                    check(b.serviceTicks() - mark <= PlanningBudget.WORK_SCALE, "Oversized recovery copy");
                    if (finished) break;
                    check(cache.cacheMetrics().entry().entries() == 0, "Partially published a template");
                }
                long scans = 1L + RECIPES.size() + macros.size() + retained.size() + goals.size() + external.size() + bodies.size();
                check(b.serviceTicks() - start == scans * PlanningBudget.Operation.SCAN.ticks &&
                        b.threadTicks() == order && b.reservedBytes() == bytes, "Repeated or misattributed copy");
                var saved = retry.result();
                long finished = b.serviceTicks();
                check(saved != null && retry.step() && b.serviceTicks() == finished && lookup(cache, model) == saved,
                        "A completed copy restarted or was not visible");
                check(saved.weight == 3L + 10L * width, "Reduced the independent capacity bound");
                macros.clear(); retained.clear(); bodies.clear(); external.clear(); goals.clear();
                check(saved.recipes.size() == width && saved.retained.size() == width / 2 &&
                        saved.goals.size() == width && saved.external.size() == width && saved.bodies.size() == width &&
                        saved.recipes.get(width - 1).id().equals("macro" + (width - 1)), "Retained borrowed builders");
                try { saved.bodies.clear(); throw new AssertionError("Exposed mutable bodies"); }
                catch (UnsupportedOperationException expected) {}
            }
        }
        check(b.reservedBytes() == 0 && cache.cacheMetrics().preparation().entries() == 0, "Sliced copy leaked");
    }

    private static void sharedClosure() {
        var compiler = new GraphCompiler<>(RECIPES);
        var cache = compiler.recoveryTemplates;
        var b = budget();
        var macros = FrozenRecipes.owned(new ArrayList<>(MACROS));
        try (var source = RecipeCountModel.create(compiler, "out", 1, Map.of("ore", 1L), Map.of(), Set.of(), Set.of(), false, b);
             var fresh = RecipeCountModel.create(compiler, "out", 3, Map.of("ore", 3L), Map.of(), Set.of(), Set.of(), false, b)) {
            lookup(cache, source); lookup(cache, source);
            var value = save(cache, source, macros, macros, BODIES);
            check(value != null && value.sources == source.recipes && value.recipes == macros && source.recipes == fresh.recipes,
                    "Copied an immutable closure or completed recipe view");
            long start = b.serviceTicks();
            check(lookup(cache, fresh) == value && b.serviceTicks() - start ==
                    (2L + fresh.goals.size() + fresh.external.size()) * PlanningBudget.Operation.SCAN.ticks,
                    "Rescanned a shared closure on hit");
        }
        check(b.reservedBytes() == 0, "Closure handoff leaked");
    }

    private static void matchingTurns() {
        var cache = new CountRecoveryTemplates<String>();
        var goals = new LinkedHashMap<String, BigInteger>();
        var external = new LinkedHashSet<String>();
        for (int i = 0; i < 96; i++) {
            goals.put("g" + i, BigInteger.ONE);
            external.add("s" + i);
        }
        goals.put("unused", BigInteger.ZERO);
        // These independent balance rows have no charged recipe incidence.
        // They must consume order work before any template lookup can start.
        var small = new PlanningBudget(0, 64, 64, 0, 1L << 20, () -> false, System::nanoTime);
        try (var ignored = RecipeCountModel.forShell(RECIPES, goals, Map.of(), external, small)) {
            throw new AssertionError("Independent goals were free");
        } catch (PlanningBudget.Exhausted limit) {
            check(limit.limit() == PlanningBudget.Limit.SEARCH_LIMIT && small.reservedBytes() == 0,
                    "Incorrect stop or leaked partial model");
        }
        try (var model = RecipeCountModel.forShell(RECIPES, goals, Map.of(), external, budget())) {
            lookup(cache, model); lookup(cache, model);
            check(save(cache, model, MACROS, MACROS, BODIES) != null, "Missing wide template");
        }
        for (int change = 0; change < 4; change++) {
            var targets = new LinkedHashMap<>(goals);
            var supplied = new LinkedHashSet<>(external);
            var recipes = new ArrayList<>(RECIPES);
            if (change == 1) targets.put("g95", BigInteger.ZERO);
            if (change == 2) { supplied.remove("s95"); supplied.add("other"); }
            if (change == 3) recipes.set(1, recipe("b", "other", "out"));
            var b = new PlanningBudget(0, 64 + targets.size(), 64, 0, 1L << 20, () -> false, System::nanoTime);
            try (var model = RecipeCountModel.forShell(recipes, targets, Map.of(), supplied, b)) {
                b.charge(b.remainingWork());
                long before = b.threadTicks(), service = b.serviceTicks();
                var cursor = cache.match(model);
                int turns = 0;
                while (true) {
                    long visit = b.serviceTicks();
                    boolean done = CountFrontierChecks.visit(b, 1, cursor::step);
                    check(b.serviceTicks() - visit <= PlanningBudget.WORK_SCALE, "Template key ignored its turn");
                    if (done) break;
                    check(++turns < 100, "Template key restarted");
                }
                check((cursor.result() != null) == (change == 0) && turns > 20, "Lost source or boundary identity");
                check(before == b.threadTicks() && service < b.serviceTicks() && b.cacheAccessWork() > 0 &&
                        b.cachePreparationWork() == 0 && b.failureDetail().isEmpty(), "Matching borrowed order or write work");
                long completed = b.serviceTicks();
                check(cursor.step() && b.serviceTicks() == completed, "Completed match was charged again");
            }
            check(b.reservedBytes() == 0, "Template matching leaked");
        }
    }

    private static void scopes() {
        var cache = new CountRecoveryTemplates<String>();
        try (var first = model(RECIPES, 1, 1, Set.of(), budget())) {
            lookup(cache, first); lookup(cache, first); check(save(cache, first, MACROS, MACROS, BODIES) != null, "No scope fixture");
        }
        for (int variant = 0; variant < 5; variant++) {
            var recipes = new ArrayList<>(RECIPES); Set<String> external = Set.of();
            if (variant == 1) Collections.reverse(recipes);
            if (variant == 2) recipes.set(0, recipe("a", "different", "mid"));
            if (variant == 3) recipes.add(recipe("new-producer", "fuel", "mid"));
            if (variant == 4) external = Set.of("ore");
            try (var model = model(recipes, 11, 9, external, budget())) {
                check((lookup(cache, model) != null) == (variant == 0), "Source/external boundary ignored: " + variant);
            }
        }
        try (var model = model(RECIPES, 1, 1, Set.of(), budget())) {
            var distinct = List.of(recipe("other", "ore", "out"));
            var template = save(cache, model, MACROS, distinct, BODIES);
            check(template != null && template.recipes != template.retained,
                    "Equal-sized but distinct macro views shared an incorrect index");
            var rebound = recipe("macro", "ore", "out");
            var equal = save(cache, model, MACROS, List.of(rebound), BODIES);
            check(rebound.equals(MACROS.get(0)) && equal != null && equal.retained.get(0) == rebound,
                    "An equal recipe record replaced another binding");
            var returns = recipe("return", "catalyst", "catalyst");
            check(!equal.mayReturnInputs && save(cache, model, List.of(rebound, returns), MACROS, BODIES).mayReturnInputs,
                    "Fuel eligibility ignored a return outside the preferred view");
            try (var writer = cache.prepare(model, MACROS, MACROS, BODIES)) {
                check(!CountFrontierChecks.visit(model.budget, 1, writer::step), "Writer did not pause");
                model.graphMode = GraphMode.ACYCLIC;
                CountFrontierChecks.finish(model.budget, 1, writer::step);
                check(writer.result() == null && lookup(cache, model) == null, "Writer crossed a scope change");
            }
        }
    }

    private static void missAtTurnBoundary() {
        var cache = new CountRecoveryTemplates<String>();
        try (var source = model(RECIPES, 1, 1, Set.of(), budget())) {
            lookup(cache, source); lookup(cache, source);
            check(save(cache, source, MACROS, MACROS, BODIES) != null, "Missing boundary template");
        }
        var goals = new LinkedHashMap<String, BigInteger>();
        goals.put("ignored", BigInteger.ZERO);
        goals.put("mid", BigInteger.ONE);
        var b = new PlanningBudget(0, 4096, 4096, 0, 1L << 20, () -> false, System::nanoTime);
        try (var model = RecipeCountModel.forShell(RECIPES, goals, Map.of(), Set.of(), b);
             var compile = new CountMacroCompilation<>(model, b)) {
            model.recoveryTemplates = cache;
            long before = b.threadTicks(), service = b.serviceTicks(), misses = cache.cacheMetrics().entry().misses();
            check(!CountFrontierChecks.visit(b, 1, compile::step) && b.threadTicks() == before &&
                    b.serviceTicks() - service == PlanningBudget.WORK_SCALE && cache.cacheMetrics().entry().misses() == misses + 1,
                    "A completed miss started compilation on an exhausted turn");
            CountFrontierChecks.finish(b, 1, compile::step);
            check(b.threadTicks() > before && cache.cacheMetrics().entry().misses() == misses + 1 &&
                    compile.view() == CountMacroCompilation.View.UNCHANGED, "Miss restarted or discovery escaped order work");
        }
        check(b.reservedBytes() == 0, "Miss handoff leaked");
    }

    private static void boundaries() {
        for (int cut = 1; cut <= 8; cut++) {
            var cache = new CountRecoveryTemplates<String>(); var checks = new AtomicInteger(); var armed = new AtomicBoolean(); int limit = cut;
            var b = new PlanningBudget(0, 4_000_000, 128L << 20, () -> armed.get() && checks.incrementAndGet() >= limit, System::nanoTime);
            try (var model = model(RECIPES, 1, 1, Set.of(), b)) {
                lookup(cache, model); lookup(cache, model); long before = b.nodes(), peak = b.peakBytes(); armed.set(true);
                try { save(cache, model, MACROS, MACROS, BODIES); } catch (CancellationException expected) {}
                check(b.nodes() == before && b.peakBytes() == peak && cache.cacheMetrics().preparation().estimatedBytes() == 0,
                        "Cancelled retention leaked or charged the solver");
                if (cut <= 7) check(cache.cacheMetrics().entry().entries() == 0, "Cancelled template was published");
            }
            check(b.reservedBytes() == 0, "Cancelled fixture leaked");
            try (var retry = model(RECIPES, 1, 1, Set.of(), budget())) {
                check(save(cache, retry, MACROS, MACROS, BODIES) != null, "Cancellation poisoned retry");
            }
        }
        for (int scans = 0; scans <= 15; scans++) {
            var cache = new CountRecoveryTemplates<String>(); var b = budget();
            try (var model = model(RECIPES, 1, 1, Set.of(), b)) {
                lookup(cache, model); lookup(cache, model); long before = b.nodes(), peak = b.peakBytes();
                check(b.tryCacheScan((int) PlanningBudget.CACHE_PREPARATION_WORK * 4 - scans), "Cannot set partial quota");
                // One scope, two sources, one shared view, one goal and one body.
                // Port sizes and payload weights bound residency independently.
                long mark = b.serviceTicks();
                check((save(cache, model, MACROS, MACROS, BODIES) != null) == (scans >= 6) &&
                        b.serviceTicks() - mark == (scans >= 6 ? 6L * PlanningBudget.Operation.SCAN.ticks : 0),
                        "Wrong partial retention boundary: " + scans);
                check(b.nodes() == before && b.peakBytes() == peak && b.failureDetail().isEmpty() &&
                        cache.cacheMetrics().preparation().estimatedBytes() == 0, "Partial retention leaked");
            }
        }
        var cache = new CountRecoveryTemplates<String>(); var clock = new AtomicLong();
        var b = new PlanningBudget(1, 4_000_000, 128L << 20, () -> false, clock::get);
        try (var model = model(RECIPES, 1, 1, Set.of(), b)) {
            lookup(cache, model); lookup(cache, model); clock.set(1_000_000);
            try { save(cache, model, MACROS, MACROS, BODIES); throw new AssertionError("Timeout ignored"); }
            catch (PlanningBudget.Exhausted expected) { check(expected.limit() == PlanningBudget.Limit.TIMEOUT, "Wrong timeout"); }
            check(cache.cacheMetrics().entry().entries() == 0 && cache.cacheMetrics().preparation().estimatedBytes() == 0,
                    "Timed retention was published or leaked");
        }
    }

    private static void concurrency(boolean remembering) throws Exception {
        var cache = new CountRecoveryTemplates<String>();
        try (var initial = model(RECIPES, 1, 1, Set.of(), budget())) {
            lookup(cache, initial); lookup(cache, initial); save(cache, initial, MACROS, MACROS, BODIES);
        }
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var armed = new AtomicBoolean();
        var b = new PlanningBudget(0, 4_000_000, 128L << 20, () -> {
            if (armed.get()) {
                entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Recovery gate timed out"); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }
            return false;
        }, System::nanoTime);
        var pool = Executors.newFixedThreadPool(2);
        try (var left = model(RECIPES, 3, 3, Set.of(), b); var right = model(RECIPES, 5, 5, Set.of(), budget())) {
            armed.set(true);
            var first = pool.submit(() -> { if (remembering) save(cache, left, MACROS, MACROS, BODIES); else lookup(cache, left); });
            check(entered.await(5, TimeUnit.SECONDS), "No recovery callback");
            var second = pool.submit(() -> {
                check(cache.cacheMetrics().entry().entries() >= 1, "Complete entry disappeared");
                check(lookup(cache, right) != null, "Concurrent current-stock request lost its template");
                if (remembering) {
                    check(cache.cacheMetrics().preparation().estimatedBytes() > 0, "Unaccounted recovery preparation");
                    check(save(cache, right, MACROS, MACROS, BODIES) == null && right.budget.cachePreparationWork() == 0,
                            "Contending retention repeated preparation");
                }
            });
            try { second.get(2, TimeUnit.SECONDS); } finally { release.countDown(); }
            first.get(5, TimeUnit.SECONDS);
        } finally { release.countDown(); pool.shutdownNow(); }
        check(b.reservedBytes() == 0, "Concurrent snapshot leaked");
        check(cache.cacheMetrics().preparation().estimatedBytes() == 0, "Completed preparation leaked");
    }

    private static void evictedSnapshot() throws Exception {
        var cache = new CountRecoveryTemplates<String>();
        try (var model = model(RECIPES, 1, 1, Set.of(), budget())) {
            lookup(cache, model); lookup(cache, model); check(save(cache, model, MACROS, MACROS, BODIES) != null, "No eviction fixture");
        }
        var entered = new CountDownLatch(1); var release = new CountDownLatch(1); var armed = new AtomicBoolean();
        var b = new PlanningBudget(0, 4_000_000, 128L << 20, () -> {
            if (armed.get()) {
                entered.countDown();
                try { if (!release.await(10, TimeUnit.SECONDS)) throw new AssertionError("Eviction gate timed out"); }
                catch (InterruptedException e) { throw new AssertionError(e); }
            }
            return false;
        }, System::nanoTime);
        var pool = Executors.newSingleThreadExecutor();
        try (var waiting = model(RECIPES, 1, 1, Set.of(), b)) {
            armed.set(true); var old = pool.submit(() -> lookup(cache, waiting));
            check(entered.await(5, TimeUnit.SECONDS), "Snapshot did not pause");
            for (int i = 0; i < 8; i++) try (var next = model(RECIPES, 1, 1, Set.of("boundary" + i), budget())) {
                check(save(cache, next, MACROS, MACROS, BODIES) != null, "Replacement failed");
            }
            var before = cache.cacheMetrics().entry();
            check(before.entries() == 8 && before.evictions() == 1, "Template cache is unbounded");
            release.countDown(); check(old.get(5, TimeUnit.SECONDS) != null, "Valid evicted snapshot was lost");
            try (var fresh = model(RECIPES, 1, 1, Set.of(), budget())) {
                check(lookup(cache, fresh) == null, "Evicted snapshot was resurrected");
            }
            var after = cache.cacheMetrics().entry();
            check(before.entries() == after.entries() && before.estimatedBytes() == after.estimatedBytes(), "Snapshot changed residency");
        } finally { release.countDown(); pool.shutdownNow(); }
        check(b.reservedBytes() == 0, "Evicted snapshot leaked");
    }

    private static RecipeCountModel<String> model(List<GraphRecipe<String>> recipes, long amount, long stock, Set<String> external, PlanningBudget b) {
        return RecipeCountModel.forShell(recipes, Map.of("out", BigInteger.valueOf(amount)), Map.of("ore", stock), external, b);
    }
    private static GraphRecipe<String> recipe(String id, String from, String to) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, 1L));
    }
    private static PlanningBudget budget() { return new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime); }
    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
