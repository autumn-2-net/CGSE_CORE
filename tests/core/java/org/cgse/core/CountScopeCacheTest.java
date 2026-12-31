// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** True cache hits through independent, equal keys. Even a common material
 * hash must not run an unbounded comparison on one visit or under a lock. */
public final class CountScopeCacheTest {
    private static GraphCompiler<Key> owner;
    private static int callbacks, max;
    private static PlanningBudget interrupt;

    private record Key(int id) {
        private static void watch() {
            callbacks++;
            if (owner != null && (Thread.holdsLock(owner) || Thread.holdsLock(owner.countClosures) ||
                    Thread.holdsLock(owner.countCatalogs))) throw new AssertionError("Host callback under cache lock");
            if (interrupt != null) interrupt.cancel();
        }

        @Override public int hashCode() { watch(); return id >= 1000 ? 0 : id; }
        @Override public boolean equals(Object other) { watch(); return other instanceof Key key && id == key.id; }
    }

    public static void main(String[] args) {
        warmed();
        collisions();
        interrupted();
        interleaved();
        System.out.println("Count scope lookup peak host callbacks per visit=" + max);
    }

    private static PlanningBudget budget(long writes, long bytes) {
        return new PlanningBudget(0, 100_000, 100_000, writes, bytes, () -> false, System::nanoTime);
    }

    private static PlanningBudget budget() { return budget(8192, 4L << 20); }

    private static GraphRecipe<Key> source(String id, int raw) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(new Key(raw), 1)), Map.of(new Key(1), 1L));
    }

    private static Map<Key, Long> seeds(int n) {
        var result = new LinkedHashMap<Key, Long>();
        for (int i = 0; i < n; i++) result.put(new Key(i == n / 2 ? 1 : 10 + i), 1L);
        return result;
    }

    private static Set<String> excluded() {
        var result = new LinkedHashSet<String>();
        for (int i = 0; i < 128; i++) result.add("skip" + i);
        return result;
    }

    private static Set<Key> supplies(boolean reverse) {
        var result = new LinkedHashSet<Key>();
        // All 64 keys collide with one another.
        for (int i = 0; i < 64; i++) result.add(new Key(1000 + (reverse ? 63 - i : i)));
        return result;
    }

    private static void warmed() {
        owner = new GraphCompiler<>(List.of(source("Aa", 2), source("BB", 3)));
        for (int i = 0; i < 2; i++) {
            var b = budget();
            try (var model = RecipeCountModel.forBounds(owner, new Key(1), 1, Map.of(), seeds(256),
                    supplies(false), excluded(), b)) {
                check(model != null && model.keys.size() == 258, "No warm model");
            }
            check(b.reservedBytes() == 0, "Publication leak");
        }
        verifyHit(owner.countClosures, Set.of());
        verifyHit(owner.countCatalogs, supplies(true));
        var b = budget(0, 4L << 20);
        b.compilationCharge(b.remainingCompilationWork());
        long prior = owner.cacheMetrics().caches().get("count_catalog").hits();
        try (var current = RecipeCountModel.forBounds(owner, new Key(1), 3, Map.of(), seeds(256),
                supplies(true), excluded(), b)) {
            check(current.goals.get(new Key(1)).intValueExact() == 4 && b.searchWork() > 0 &&
                    owner.cacheMetrics().caches().get("count_catalog").hits() > prior, "Lost current RHS or hit");
        }
        check(b.reservedBytes() == 0, "Model leak");
    }

    private static <V> void verifyHit(CountScopeCache<Key, V> cache, Set<Key> supplied) {
        var b = budget(0, 1);
        b.reserve(1);
        b.compilationCharge(b.remainingCompilationWork());
        b.charge(b.remainingWork());
        var roots = seeds(256).keySet();
        long before = b.threadTicks();
        try (var lookup = new CountScopeLookup<>(cache,
                new Key(1), roots, excluded(), supplied, b, null)) {
            for (int i = 0; ; i++) {
                callbacks = 0;
                long start = b.serviceTicks();
                boolean done = CountFrontierChecks.visit(b, 1, lookup::step);
                max = Math.max(max, callbacks);
                check(callbacks <= 8 && b.serviceTicks() - start <= PlanningBudget.WORK_SCALE, "Unsplit lookup");
                if (done) break;
                check(i < 2000 && lookup.hit() == null, "Stalled or partial match");
            }
            check(lookup.hit() != null && b.threadTicks() == before && b.cachePreparationWork() == 0,
                    "Hit required workspace or order work");
        } finally { b.release(1); }
        check(b.reservedBytes() == 0, "Lookup leak");
    }

    private static void collisions() {
        owner = new GraphCompiler<>(List.of(source("Aa", 1000), source("BB", 1001)));
        // Aa and BB collide as strings. The two raw inputs and all seed
        // variants also collide. Each missing key changes an actual row.
        for (int i = 0; i < 16; i++) {
            var b = budget();
            var roots = new LinkedHashMap<Key, Long>();
            roots.put(new Key((i & 1) == 0 ? 1200 : 1201), 1L);
            roots.put(new Key((i & 1) == 0 ? 1201 : 1200), 1L);
            var supply = new Key((i & 2) == 0 ? 1000 : 1001);
            String omit = (i & 4) == 0 ? "Aa" : "BB";
            var raw = new Key(omit.equals("Aa") ? 1001 : 1000);
            try (var model = RecipeCountModel.forBounds(owner, new Key(1), 1, Map.of(), roots, Set.of(supply),
                    Set.of(omit), b)) {
                check(model != null && model.recipes.size() == 1 && !model.recipes.get(0).id().equals(omit),
                        "Exclusion collision");
                check(model.keys.subList(1, 3).equals(List.copyOf(roots.keySet())), "Seed order collision");
                check(model.rowKeys.contains(raw) != raw.equals(supply), "External supply collision");
            }
            check(b.reservedBytes() == 0, "Collision leak");
        }
        var after = owner.cacheMetrics().caches().get("count_catalog");
        check(after.entries() == 8 && after.hits() == 7, "Mixed distinct orders or failed to warm");
    }

    private static void interrupted() {
        for (int mode = 0; mode < 3; mode++) {
            owner = new GraphCompiler<>(List.of(source("one", 2)));
            var b = budget(8192, mode == 0 ? 800 : 1L << 20);
            try (var work = new CountClosureCompilation<>(owner, new Key(1), Set.of(), excluded(), b, Set.of())) {
                if (mode == 0) {
                    check(work.step() && work.result() != null && b.peakBytes() == 800 && b.cachePreparationWork() == 0,
                            "Optional copy denied the closure");
                } else {
                    while (b.cachePreparationWork() == 0)
                        check(!CountFrontierChecks.visit(b, 1, work::step), "Writer did not pause");
                    check(b.reservedBytes() > 800, "Uncharged exclusion copy");
                    if (mode == 1) {
                        b.cancel();
                        try { work.step(); throw new AssertionError("Cancelled writer resumed"); }
                        catch (CancellationException expected) { /* No partial publication. */ }
                    } else {
                        b.tryCacheScan((int) (b.remainingCachePreparationTicks() / PlanningBudget.Operation.SCAN.ticks));
                        check(work.step() && work.result() != null, "Quota refusal lost computed closure");
                    }
                }
            }
            check(b.reservedBytes() == 0 && owner.cacheMetrics().caches().get("count_closure").entries() == 0,
                    "Partial snapshot escaped");
        }
        var b = budget();
        try (var work = new CountClosureCompilation<>(owner, new Key(1), Set.of(), Set.of(), b, Set.of())) {
            interrupt = b;
            try { work.step(); throw new AssertionError("Late cancellation ignored"); }
            catch (CancellationException expected) { /* Last digest callback. */ }
            finally { interrupt = null; }
        }
        check(owner.cacheMetrics().caches().get("count_closure").entries() == 0 && b.reservedBytes() == 0,
                "Cancelled digest retained");
    }

    private static GraphCompiler.CountClosure<Key> build(int target) {
        var b = budget();
        var result = owner.countClosure(new Key(target), seeds(16).keySet(), Set.of(), b);
        check(result != null && result.keys().get(0).id == target && b.reservedBytes() == 0, "Wrong closure owner");
        return result;
    }

    private static void interleaved() {
        owner = new GraphCompiler<>(List.of());
        var b = budget();
        try (var first = new CountClosureCompilation<>(owner, new Key(1000), seeds(16).keySet(), Set.of(), b, Set.of())) {
            while (owner.cacheMetrics().caches().get("count_closure").misses() == 0)
                check(!CountFrontierChecks.visit(b, 1, first::step), "Writer finished early");
            var latest = build(1000);
            check(first.step() && first.result() != latest && build(1000) == latest, "Overwrote a concurrent publication");
        }
        var original = build(1000);
        try (var reader = new CountClosureCompilation<>(owner, new Key(1000), seeds(16).keySet(), Set.of(), b, Set.of())) {
            // Digest and first comparisons, before the original entry is evicted.
            for (int i = 0; i < 5; i++) check(!CountFrontierChecks.visit(b, 1, reader::step), "Reader finished early");
            for (int i = 1; i <= 17; i++) build(1000 + i);
            check(reader.step() && reader.result() == original, "Suspended reader changed bucket");
            check(build(1000) != original, "Evicted entry reinserted by a reader");
        }
        var state = owner.cacheMetrics().caches().get("count_closure");
        check(state.entries() == 16 && state.evictions() == 3 && b.reservedBytes() == 0, "LRU ownership leak");
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
