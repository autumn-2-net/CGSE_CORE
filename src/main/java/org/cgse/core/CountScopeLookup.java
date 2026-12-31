// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Streaming digest and exact comparison for both all-source caches.
 * A digest only selects candidates. No user key runs under a cache lock. */
final class CountScopeLookup<K, V> implements AutoCloseable {
    record Prefix(int hash, int seeds, int targetAt, String firstExcluded) {}

    private final CountScopeCache<K, V> cache;
    private final K target;
    private final Set<K> seeds, external;
    private final Set<String> excluded;
    private final PlanningBudget budget;
    private Prefix prefix;
    private int hash, targetHash, exclusionHash, supplyHash, index, targetAt = -1;
    private String firstExcluded;
    private Iterator<K> roots, supply;
    private Iterator<String> omissions;
    private CountScopeCache.Bucket<K, V> bucket;
    private CountScopeCache.Entry<K, V> candidate;
    private int position;
    private K material;
    private CountCatalog.Source<K> collision;
    private Object stamp;
    private V hit;
    private boolean done, declined;
    private List<String> retained;
    private long memory;

    CountScopeLookup(CountScopeCache<K, V> cache, K target, Set<K> seeds, Set<String> excluded,
                     Set<K> external, PlanningBudget budget, Prefix prefix) {
        this.cache = cache;
        this.target = target;
        this.seeds = seeds;
        this.excluded = excluded;
        this.external = external;
        this.budget = budget;
        this.prefix = prefix;
    }

    Prefix prefix() { return prefix; }
    V hit() { return hit; }
    boolean declined() { return declined; }

    boolean step() {
        if (done) return true;
        try {
            do {
                budget.cacheScan();
                if (bucket == null) {
                    if (!digest()) continue;
                    budget.checkpoint();
                    bucket = cache.candidates(hash);
                    if (bucket == null) return finish(null);
                    stamp = bucket.stamp;
                } else {
                    if (!matches()) {
                        candidate = null;
                        collision = null;
                        if (++position == bucket.entries.size()) return finish(null);
                    } else if (!roots.hasNext() && index == candidate.excluded.size() &&
                            !supply.hasNext() && collision == null) return finish(candidate);
                }
            } while (!budget.yieldRequested());
            return false;
        } catch (RuntimeException failure) {
            budget.failedLookup("count_scope", failure);
            declined = true;
            close();
            return true;
        }
    }

    private boolean digest() {
        if (prefix == null) {
            if (roots == null) {
                hash = targetHash = target.hashCode();
                roots = seeds.iterator();
                omissions = excluded.iterator();
            } else if (roots.hasNext()) {
                var seed = roots.next();
                int next = seed.hashCode();
                hash = 31 * hash + next;
                if (next == targetHash && target.equals(seed)) targetAt = index;
                index++;
            } else {
                var id = Objects.requireNonNull(omissions.next());
                if (firstExcluded == null) firstExcluded = id;
                exclusionHash += id.hashCode();
            }
            if (roots.hasNext() || omissions.hasNext()) return false;
            prefix = new Prefix(31 * hash + exclusionHash, index, targetAt, firstExcluded);
            if (!external.isEmpty()) {
                supply = external.iterator();
                return false;
            }
        } else if (supply != null && supply.hasNext()) {
            supplyHash += supply.next().hashCode();
            if (supply.hasNext()) return false;
        }
        hash = 31 * prefix.hash() + supplyHash;
        return true;
    }

    private boolean matches() {
        if (candidate == null) {
            candidate = bucket.entries.get(position);
            if (candidate.seeds != prefix.seeds() || candidate.targetAt != prefix.targetAt() ||
                    candidate.supplied != external.size() || candidate.excluded.size() != excluded.size() ||
                    !Objects.equals(target, candidate.keys.get(0))) return false;
            roots = seeds.iterator();
            supply = external.iterator();
            index = 0;
        } else if (roots.hasNext()) {
            int ordinal = index++;
            int at = ordinal == candidate.targetAt ? 0 :
                    candidate.targetAt < 0 || ordinal < candidate.targetAt ? ordinal + 1 : ordinal;
            if (!Objects.equals(roots.next(), candidate.keys.get(at))) return false;
            if (!roots.hasNext()) index = 0;
        } else if (index < candidate.excluded.size()) {
            return excluded.contains(candidate.excluded.get(index++));
        } else {
            // Even if every supplied key has the same hash, a comparison
            // only advances one position in the retained chain per scan.
            if (collision == null) {
                material = supply.next();
                collision = candidate.external.get(material.hashCode());
                if (collision == null) return false;
            }
            if (Objects.equals(material, collision.material())) collision = null;
            else if ((collision = collision.next()) == null) return false;
        }
        return true;
    }

    private boolean finish(CountScopeCache.Entry<K, V> match) {
        budget.checkpoint();
        hit = cache.checked(match);
        bucket = null;
        candidate = null;
        roots = supply = null;
        omissions = null;
        material = null;
        return done = true;
    }

    /** Seed order is already in the paid closure. External material keys
     * are owned by the published catalog. Only a list of multiple exclusion
     * names needs a private copy. A refusal skips optional retention. */
    boolean prepare() {
        if (declined) return true;
        if (retained == null) {
            if (excluded.size() < 2) {
                retained = excluded.isEmpty() ? List.of() : List.of(prefix.firstExcluded());
                return true;
            }
            long bytes = 64L + 8L * excluded.size();
            if (excluded.size() > budget.remainingCachePreparationTicks() / PlanningBudget.Operation.SCAN.ticks ||
                    !budget.tryReserveSpare(bytes)) return declined = true;
            memory = bytes;
            retained = new ArrayList<>(excluded.size());
            omissions = excluded.iterator();
        }
        while (omissions != null && omissions.hasNext()) {
            if (!budget.tryCacheScan(1)) return declined = true;
            retained.add(Objects.requireNonNull(omissions.next()));
            if (budget.yieldRequested()) return false;
        }
        return true;
    }

    void publish(V value, GraphCompiler.CountClosure<K> closure, Map<Integer, CountCatalog.Source<K>> supplied) {
        budget.cacheScan();
        cache.publish(stamp, new CountScopeCache.Entry<>(prefix, closure,
                Collections.unmodifiableList(retained), supplied, external.size(), hash, value));
    }

    @Override public void close() {
        done = true;
        bucket = null;
        candidate = null;
        collision = null;
        retained = null;
        budget.release(memory);
        memory = 0;
    }
}
