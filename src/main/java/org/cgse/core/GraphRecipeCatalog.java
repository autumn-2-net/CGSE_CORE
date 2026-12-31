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
        long weight() { return (long) growing.size() + returned.size(); }
        boolean covers(K key) { return roots == null || roots.contains(key); }
    }

    private record Scope<K>(Startup<K> index, long bytes) {}
    private Startup<K> complete;
    private LinkedHashMap<Long, Scope<K>> scopes;
    private long startupBytes, startupWeight, startupHits, startupMisses, replacements;

    GraphRecipeCatalog(List<GraphRecipe<K>> recipes, Map<K, List<GraphRecipe<K>>> index) {
        this(recipes, index, null);
    }

    GraphRecipeCatalog(List<GraphRecipe<K>> recipes, Map<K, List<GraphRecipe<K>>> index,
                       Map<K, List<Read<K>>> reads) {
        this.reads = reads == null ? Map.of() : reads;
        this.recipes = FrozenRecipes.freeze(recipes);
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

    /** The stamp is a hint only. The borrower checks every requested
     * root outside the monitor before any table can be used as evidence. */
    Startup<K> startup(PlanningBudget budget, long stamp) {
        try {
            budget.cacheScan();
            synchronized (this) {
                if (complete != null || scopes == null || stamp == 0) return complete;
                var found = scopes.get(stamp);
                return found == null ? null : found.index();
            }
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
    synchronized boolean rememberStartup(long stamp, Startup<K> entry, long payload) {
        long bytes = payload + 192L;
        if (bytes > MAX_STARTUP_BYTES || complete != null) return false;
        if (entry.roots() == null) {
            if (scopes != null) replacements += scopes.size();
            scopes = null;
            complete = entry;
            startupWeight = entry.weight();
            startupBytes = bytes;
            return true;
        }
        if (scopes == null) scopes = new LinkedHashMap<>(16, 0.75f, true);
        var old = scopes.get(stamp);
        long discard = stamp;
        if (old == null && bytes > MAX_STARTUP_BYTES - startupBytes) {
            var eldest = scopes.entrySet().iterator().next();
            discard = eldest.getKey();
            old = eldest.getValue();
        }
        // One admission is one bounded transfer. Never evict a series of
        // useful small entries just to decline a larger, speculative write.
        if (old != null) {
            if (bytes > MAX_STARTUP_BYTES - (startupBytes - old.bytes())) return false;
            scopes.remove(discard);
            startupBytes -= old.bytes();
            startupWeight -= old.index().weight();
            replacements++;
        }
        scopes.put(stamp, new Scope<>(entry, bytes));
        startupBytes += bytes;
        startupWeight += entry.weight();
        return true;
    }

    synchronized GraphCompiler.CacheEntry startupMetrics() {
        int count = complete != null ? 1 : scopes != null ? scopes.size() : 0;
        return new GraphCompiler.CacheEntry(count, startupWeight, startupBytes, startupHits, startupMisses, replacements);
    }
}
