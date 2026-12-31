// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Immutable recipe ownership and a bounded, inventory-independent startup index.
 * Preparation is charged and sliced by the guard that first needs it. */
final class GraphRecipeCatalog<K> extends AbstractList<GraphRecipe<K>> implements RandomAccess {
    private static final long MAX_STARTUP_BYTES = 16L << 20;
    private final List<GraphRecipe<K>> recipes;
    // Borrow the owning compiler's immutable physical-output index. No second
    // per-key hash table or unbudgeted recipe scan is needed for boundaries.
    private final Map<K, List<GraphRecipe<K>>> producers;
    record Read<K>(int preceding, GraphRecipe<K> recipe) {}
    private final Map<K, List<Read<K>>> reads;
    record Startup<K>(Map<K, List<GraphRecipe<K>>> growing, Map<K, List<GraphRecipe<K>>> returned,
                      Set<K> transfers, Set<K> lotGains, Set<K> roots) {
        // A growing node in the closed support can also be a new root
        // if its global transfer flag is already known to be positive.
        boolean covers(K key) {
            return roots == null || roots.contains(key) || growing.containsKey(key) && transfers.contains(key);
        }
    }
    private volatile Startup<K> startup;
    private long startupBytes, startupHits, startupMisses, replacements;

    GraphRecipeCatalog(List<GraphRecipe<K>> recipes, Map<K, List<GraphRecipe<K>>> index) {
        this(recipes, index, null);
    }

    GraphRecipeCatalog(List<GraphRecipe<K>> recipes, Map<K, List<GraphRecipe<K>>> index,
                       Map<K, List<Read<K>>> reads) {
        this.reads = reads == null ? Map.of() : reads;
        this.recipes = List.copyOf(recipes);
        producers = index == null ? null : Collections.unmodifiableMap(index);
    }

    @Override public GraphRecipe<K> get(int index) { return recipes.get(index); }
    @Override public int size() { return recipes.size(); }
    List<GraphRecipe<K>> fixedRecipes() { return recipes; }

    /** Full physical output membership, independent of source preferences. */
    Map<K, List<GraphRecipe<K>>> producerIndex() { return producers; }
    boolean producerIndexAvailable() { return producers != null; }
    boolean soleProducer(Object key, GraphRecipe<?> recipe) {
        var sources = producers == null ? null : producers.get(key);
        return sources != null && sources.size() == 1 && sources.get(0) == recipe;
    }

    boolean onlySourceIn(Object key, Map<String, ?> region) {
        var sources = producers == null ? null : producers.get(key);
        return sources != null && sources.size() == 1 && region.containsKey(sources.get(0).id());
    }

    boolean hasProducer(Object key) {
        // Explicit orderings may include keys with zero physical producers.
        var recipes = producers == null ? null : producers.get(key);
        return recipes != null && !recipes.isEmpty();
    }

    /** Merge only the sealed reads of this key. All physical producers
     * (including surplus above a reusable input) keep their catalog order. */
    Iterator<GraphRecipe<K>> logicalSuppliers(K key) {
        var physical = producers.getOrDefault(key, List.of());
        var virtual = reads.get(key);
        if (virtual == null) return physical.iterator();
        return new Iterator<>() {
            int next, read;
            public boolean hasNext() { return next < physical.size() || read < virtual.size(); }
            public GraphRecipe<K> next() {
                if (read < virtual.size() && virtual.get(read).preceding() == next)
                    return virtual.get(read++).recipe();
                if (next >= physical.size()) throw new NoSuchElementException();
                return physical.get(next++);
            }
        };
    }

    boolean hasStartup() { return startup != null; }

    Startup<K> startup(PlanningBudget budget) {
        try {
            budget.cacheScan();
            return startup;
        } catch (RuntimeException failure) {
            budget.failedLookup("startup_index", failure);
            return null;
        }
    }

    // Count a guard's first probe and actual borrows. Polling a builder
    // or releasing a waiting view is service, not another cache miss.
    synchronized void recordStartup(boolean hit) {
        if (hit) startupHits++;
        else startupMisses++;
    }

    /** The caller transfers a completed index and must never mutate it again. */
    synchronized boolean rememberStartup(Startup<K> entry, long bytes) {
        if (bytes > MAX_STARTUP_BYTES || startup != null && startup.roots() == null) return false;
        if (startup != null) replacements++;
        startupBytes = bytes;
        startup = entry;
        return true;
    }

    synchronized GraphCompiler.CacheEntry startupMetrics() {
        return new GraphCompiler.CacheEntry(startup == null ? 0 : 1,
                startup == null ? 0 : startup.growing.size() + startup.returned.size(), startupBytes,
                startupHits, startupMisses, replacements);
    }
}
