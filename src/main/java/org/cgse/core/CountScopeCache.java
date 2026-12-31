// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A bounded LRU of immutable count scopes. The monitor only sees integer
 * digests and internal identities. A paused reader can finish checking its
 * original candidates, even if another order evicts them in the meantime. */
final class CountScopeCache<K, V> {
    static final long MAX_WEIGHT = 32_768;
    private final int capacity;
    private final Map<Integer, Bucket<K, V>> buckets = new HashMap<>();
    private final Map<Entry<K, V>, Boolean> recency = new LinkedHashMap<>(16, 0.75f, true);
    private V latest;
    private long weight, hits, misses, evictions;
    private boolean requested, reusable;

    CountScopeCache(int capacity) { this.capacity = capacity; }

    /** Identity equality only. The material list is already frozen and
     * owned by the closure. It starts with the target, then all other
     * seed keys in request order. Remember the target's original position
     * if it also occurred among those seeds. */
    static final class Entry<K, V> {
        final int hash, seeds, targetAt;
        final List<K> keys;
        final List<String> excluded;
        final Map<Integer, CountCatalog.Source<K>> external;
        final int supplied;
        final long weight;
        final V value;

        Entry(CountScopeLookup.Prefix prefix, GraphCompiler.CountClosure<K> closure, List<String> excluded,
              Map<Integer, CountCatalog.Source<K>> external, int supplied, int hash, V value) {
            this.hash = hash;
            seeds = prefix.seeds();
            targetAt = prefix.targetAt();
            keys = closure.keys();
            this.excluded = excluded;
            this.external = external;
            this.supplied = supplied;
            weight = closure.weight() + excluded.size() + supplied;
            this.value = value;
        }
    }

    static final class Bucket<K, V> {
        final List<Entry<K, V>> entries;
        // A miss retains this token until publication, never an expired
        // collision bucket or an entire order's input collections.
        final Object stamp = new Object();

        Bucket(List<Entry<K, V>> entries) { this.entries = entries; }
    }

    synchronized Bucket<K, V> candidates(int hash) {
        reusable |= requested;
        requested = true;
        return buckets.get(hash);
    }

    synchronized V checked(Entry<K, V> match) {
        if (match == null) {
            misses++;
            return null;
        }
        hits++;
        if (recency.get(match) != null) latest = match.value;
        return match.value;
    }

    synchronized boolean reusable() { return reusable; }

    synchronized V latest() { return latest; }

    synchronized void publish(Object stamp, Entry<K, V> entry) {
        var prior = buckets.get(entry.hash);
        if (entry.weight > MAX_WEIGHT || stamp != (prior == null ? null : prior.stamp)) return;
        // Only a real collision requires copying a list of identities.
        if (prior == null) buckets.put(entry.hash, new Bucket<>(List.of(entry)));
        else {
            var next = new ArrayList<>(prior.entries);
            next.add(entry);
            buckets.put(entry.hash, new Bucket<>(Collections.unmodifiableList(next)));
        }
        recency.put(entry, Boolean.TRUE);
        latest = entry.value;
        weight += entry.weight;
        while (weight > MAX_WEIGHT || recency.size() > capacity) {
            var oldest = recency.keySet().iterator();
            var retired = oldest.next();
            oldest.remove();
            weight -= retired.weight;
            var current = buckets.get(retired.hash);
            if (current.entries.size() == 1) buckets.remove(retired.hash);
            else {
                var next = new ArrayList<>(current.entries);
                next.remove(retired);
                buckets.put(retired.hash, new Bucket<>(Collections.unmodifiableList(next)));
            }
            evictions++;
        }
    }

    synchronized GraphCompiler.CacheEntry metrics(long unitBytes) {
        return new GraphCompiler.CacheEntry(recency.size(), weight, unitBytes * weight, hits, misses, evictions);
    }
}
