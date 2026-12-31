// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Compiler-owned structural bases. Only identity and bounded metadata
 * cross the monitor. Material equality and scope scans may yield. */
final class ConservationCache<K> {
    private static final long LIMIT = 1L << 20;
    private static final int SLOTS = 8;
    private final List<Entry<K>> entries = new ArrayList<>(SLOTS);
    private long staging, generation, hits, misses, overlaps, evictions;

    private static final class Entry<K> {
        final K target;
        final List<String> excluded;
        final long bytes;
        volatile ConservationKernel<K> kernel; // published once

        Entry(K target, List<String> excluded, long bytes) {
            this.target = target;
            this.excluded = excluded;
            this.bytes = bytes;
        }

        long size() { return bytes + (kernel == null ? 0 : kernel.bytes); }
    }

    synchronized Probe lookup(K target, Set<String> excluded, PlanningBudget budget) {
        return new Probe(target, excluded, budget);
    }

    final class Probe implements AutoCloseable {
        private final K target;
        private final Set<String> excluded;
        private final PlanningBudget budget;
        private final long observed = generation;
        private List<Entry<K>> snapshot = List.copyOf(entries);
        private int next = snapshot.size(), column;
        private Entry<K> exact, donor;
        private ConservationKernel<K> kernel;
        private boolean complete, overlap;
        private Iterator<String> names;
        private List<String> saved;
        private long reserved, bytes = 96;

        private Probe(K target, Set<String> excluded, PlanningBudget budget) {
            this.target = target;
            this.excluded = excluded;
            this.budget = budget;
        }

        boolean step() {
            if (snapshot == null) return true;
            do {
                if (next > 0) {
                    budget.cacheScan();
                    var item = snapshot.get(next - 1);
                    if (item.excluded.size() == excluded.size()) {
                        if (column < item.excluded.size()) {
                            if (excluded.contains(item.excluded.get(column++))) continue;
                        } else {
                            if (Objects.equals(target, item.target)) exact = item;
                            // A shared basis will also have its column
                            // permutation and portability checked by the caller.
                            if (donor == null && item.kernel != null) donor = item;
                            if (exact != null && donor != null) return finish(null);
                        }
                    }
                    next--;
                    column = 0;
                } else if (exact != null) {
                    return finish(null);
                } else if (names == null) {
                    // A read-only order must not displace a ready basis just
                    // to record a miss. Do not retain the caller's mutable set.
                    budget.cacheScan();
                    if (!budget.tryCacheScan(1)) return finish(null);
                    if (excluded.isEmpty()) return finish(new Entry<>(target, List.of(), bytes));
                    bytes += 32L * excluded.size();
                    if (bytes > LIMIT || !budget.tryReserveSpare(bytes)) return finish(null);
                    reserved = bytes;
                    names = excluded.iterator();
                    saved = new ArrayList<>(excluded.size());
                } else if (names.hasNext()) {
                    if (!budget.tryCacheScan(1)) return finish(null);
                    String name = names.next();
                    bytes += 2L * name.length();
                    if (bytes > LIMIT) return finish(null);
                    saved.add(name);
                } else return finish(new Entry<>(target, saved, bytes));
            } while (budget.continueTurn());
            return false;
        }

        private boolean finish(Entry<K> marker) {
            synchronized (ConservationCache.this) {
                // One new marker invalidates other in-flight insertions, not
                // a complete immutable result pinned by a reader.
                // A miss can rotate the LRU, but never flush multiple
                // completed bases to publish a speculative scope.
                if (marker != null && generation == observed &&
                        marker.bytes <= LIMIT - staging - residentBytes()) {
                    entries.add(marker);
                    generation++;
                    trim();
                }
                if (exact != null && entries.remove(exact)) entries.add(exact);
                if (exact != null && exact.kernel != null) {
                    hits++;
                    kernel = exact.kernel;
                } else {
                    misses++;
                    if (donor != null) {
                        overlaps++;
                        overlap = true;
                        kernel = donor.kernel;
                        if (entries.remove(donor)) entries.add(donor);
                    }
                }
            }
            complete = true;
            release();
            return true;
        }

        ConservationKernel<K> basis() { return kernel; }
        boolean overlap() { return overlap; }

        // First observations only place a marker. A repeated observation
        // holds that particular identity, even across eviction and re-entry.
        ConservationKernel.Capture<K> retain(List<K> keys, List<BigInteger[]> rows) {
            if (!complete || exact == null || budget.remainingCachePreparationTicks() == 0) return null;
            long workspace = ConservationKernel.workspace(keys.size(), rows.size());
            synchronized (ConservationCache.this) {
                if (staging != 0 || exact.kernel != null || !entries.contains(exact)
                        || workspace > LIMIT - residentBytes()) return null;
                staging = workspace;
                var owner = exact;
                return new ConservationKernel.Capture<>(keys, rows, result -> publish(owner, result));
            }
        }

        @Override public void close() {
            complete = false;
            exact = null;
            kernel = null;
            release();
        }

        private void release() {
            snapshot = null;
            donor = null;
            names = null;
            saved = null;
            budget.release(reserved);
            reserved = 0;
        }
    }

    private synchronized void publish(Entry<K> entry, ConservationKernel<K> result) {
        staging = 0;
        if (result != null && entries.contains(entry)) {
            entry.kernel = result;
            trim();
        }
    }

    private long residentBytes() {
        long bytes = 0;
        for (var entry : entries) bytes += entry.size();
        return bytes;
    }

    private void trim() {
        long bytes = staging + residentBytes();
        while (entries.size() > SLOTS || bytes > LIMIT) {
            bytes -= entries.remove(0).size();
            evictions++;
        }
    }

    synchronized void metrics(Map<String, GraphCompiler.CacheEntry> into) {
        long weight = 0;
        for (var e : entries) weight += 1L + e.excluded.size() + (e.kernel == null ? 0 : e.kernel.weight);
        into.put("conservation_basis", new GraphCompiler.CacheEntry(entries.size(), weight, residentBytes(), hits, misses, evictions));
        into.put("conservation_overlap", new GraphCompiler.CacheEntry(0, 0, 0, overlaps, misses - overlaps, 0));
        into.put("conservation_preparation", new GraphCompiler.CacheEntry(staging == 0 ? 0 : 1, 0, staging, 0, 0, 0));
    }
}
