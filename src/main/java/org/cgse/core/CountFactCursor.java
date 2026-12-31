// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.IdentityHashMap;

/**
 * Delivery position in one writer/reader's append-only fact stream.
 * Only a checked, rejected or explicitly unsupported entry can be retired.
 * Workspace pressure parks this transfer, not the underlying search.
 */
class CountFactCursor {
    int next;
    private Object source, peer;
    private CountModelViews.View target;
    private boolean writing;
    private long waiting;
    private CountProof.Journal certified;
    private long certifiedRevision;

    CountFactCursor() {}
    CountFactCursor(int next) { this.next = next; }

    // A journal can serve several models. Its identity cannot authenticate
    // a pending row, or the offset, on a different model or destination.
    void bind(Object stream, CountModelViews.View view, Object endpoint, boolean publishing) {
        if (source == null) {
            source = stream;
            target = view;
            peer = endpoint;
            writing = publishing;
        } else if (source != stream || target != view || peer != endpoint || writing != publishing) {
            throw new IllegalArgumentException("Foreign fact stream");
        }
    }

    boolean ready(int end, PlanningBudget budget) {
        if (next >= end || waiting > budget.availableBytes()) return false;
        waiting = 0;
        return true;
    }

    void advance() {
        certified = null;
        next++;
    }

    boolean recorded(CountProof.Journal journal) {
        return journal != null && certified == journal;
    }

    void recordedAt(CountProof.Journal journal, long revision) {
        certified = journal;
        certifiedRevision = revision;
    }

    boolean recorded(PlanningBudget budget, CountProof.Journal journal, Receipts pool, long revision) {
        if (recorded(journal) && certifiedRevision == revision) return true;
        budget.cacheScan();
        if (!pool.contains(journal, target, next, revision)) return false;
        // A blocked destination keeps its own receipt even if a later
        // allocation reclaims the pool's optional index.
        recordedAt(journal, revision);
        return true;
    }

    void share(PlanningBudget budget, CountProof.Journal journal, Receipts pool, int length) {
        if (recorded(journal)) pool.remember(budget, journal, target, next, certifiedRevision, length);
    }

    /** The archive proves one implication for a destination's immutable
     * axioms. Readers of that destination still import it independently.
     * Each publishing pool owns its own table. Append-only facts use their
     * slots, while mutable bound sides also require their exact revision. */
    static final class Receipts {
        private CountProof.Journal journal;
        private IdentityHashMap<CountModelViews.View, long[]> targets;
        private long memory;

        private boolean contains(CountProof.Journal owner, CountModelViews.View target, int slot, long revision) {
            if (journal != owner || targets == null) return false;
            var recorded = targets.get(target);
            return recorded != null && slot < recorded.length && recorded[slot] == revision;
        }

        // Delivery positions belong to the active archive. A second export
        // can overflow a journal that fits the required certificate exactly.
        // Transfer its revision even when retaining new results is disabled.
        // Admit this index only after the reader had a chance to reserve.
        private void remember(PlanningBudget budget, CountProof.Journal owner, CountModelViews.View target,
                              int slot, long revision, int length) {
            if (journal != owner) clear(budget);
            budget.cacheScan();
            var recorded = targets == null ? null : targets.get(target);
            if (recorded != null && slot < recorded.length && recorded[slot] == revision) return;
            if (recorded == null || slot >= recorded.length) {
                int size = recorded == null ? length : Math.max(length, recorded.length * 2);
                long bytes = 32L + 8L * size + (recorded == null ? 128 : 0);
                if (!budget.tryReserveSpare(bytes)) return;
                memory += bytes;
                if (targets == null) targets = new IdentityHashMap<>(1);
                if (recorded != null) {
                    long old = 32L + 8L * recorded.length;
                    recorded = Arrays.copyOf(recorded, size);
                    budget.release(old);
                    memory -= old;
                } else recorded = new long[size];
                targets.put(target, recorded);
                journal = owner;
                // Reservation already checked for cancellation. Account the
                // actual transfer only after the table has been installed.
                budget.recordCacheScans(size);
            }
            recorded[slot] = revision;
        }

        void clear(PlanningBudget budget) {
            targets = null;
            journal = null;
            budget.release(memory);
            memory = 0;
        }
    }

    boolean waiting() { return waiting != 0; }

    void includeScratch(long bytes) {
        if (waiting()) waiting += Math.min(bytes, Long.MAX_VALUE - waiting);
    }

    boolean reserve(PlanningBudget budget, long bytes) {
        // Opportunistic exchange may wait for spare space. It must not
        // retire one of the frontiers whose work it was meant to share.
        if (budget.tryReserveAfterCache(bytes)) return true;
        waiting = bytes;
        return false;
    }
}
