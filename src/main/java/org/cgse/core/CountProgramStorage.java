// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** One reservation for an immutable word held by either or both count caches. */
final class CountProgramStorage {
    // Only the small structural summary index has these traversal limits.
    // Witness retention and actual scheduling do not depend on them.
    static final int MAX_VISITS = 2048, MAX_DEPTH = 64;

    static final class Word {
        final PlanStep root;
        final long bytes;
        final int nodes;
        final boolean small;
        private int owners = 1;

        private Word(PlanStep root, long bytes, int nodes, boolean small) {
            this.root = root;
            this.bytes = bytes;
            this.nodes = nodes;
            this.small = small;
        }
    }

    private final PlanningBudget budget;
    private final IdentityHashMap<PlanStep, Word> words = new IdentityHashMap<>();

    CountProgramStorage(PlanningBudget budget) {
        this.budget = budget;
    }

    // Only an optional lookup can become a miss. The recipient still
    // runs its normal folding, scheduling and physical checks.
    void failedLookup(String stage, RuntimeException failure) {
        PlanRetention.checkSignal(failure);
        var limit = PlanRetention.exhaustion(failure);
        if (limit != null) throw limit;
        budget.note(stage, "declined_cache_read; failure=" + failure.getClass().getName());
    }

    synchronized Word retain(PlanStep root, boolean summary, long room) {
        var existing = words.get(root);
        if (existing != null) {
            if (summary && !existing.small) return null;
            existing.owners++;
            return existing;
        }
        long bytes = 0;
        try {
            if (room < 256 || !budget.tryReserveSpare(256)) return null;
            bytes = 256;
            var seen = new IdentityHashMap<PlanStep, Boolean>();
            var pending = new ArrayDeque<Iterator<PlanStep>>();
            pending.push(Collections.singletonList(root).iterator());
            long visits = 1;
            int scanned = 0;
            boolean small = true;
            while (!pending.isEmpty()) {
                var cursor = pending.peek();
                if (!cursor.hasNext()) { pending.pop(); continue; }
                if ((++scanned & 63) == 0 && budget.yieldRequested()) return null;
                if (!budget.tryCacheScan(1)) return null;
                var next = cursor.next();
                if (next == null) return null;
                if (seen.containsKey(next)) continue;
                long cost = 128;
                if (next instanceof PlanStep.Sequence sequence) {
                    int size = sequence.children().size();
                    visits += size;
                    cost += 8L * size;
                    if (sequence.children() instanceof WideRepeat wide)
                        cost += 64L + (wide.count.bitLength() + 7L) / 8;
                } else if (next instanceof PlanStep.Repeat) visits++;
                small &= visits <= MAX_VISITS && pending.size() <= MAX_DEPTH + 1;
                if (summary && !small || cost > room - bytes || !budget.tryReserveSpare(cost)) return null;
                bytes += cost;
                // Fund the identity table and child cursors as the walk grows.
                // They are gone when the reservation transfers to the word.
                seen.put(next, Boolean.TRUE);
                if (next instanceof PlanStep.Sequence s) pending.push(s.children().iterator());
                else if (next instanceof PlanStep.Repeat r) pending.push(Collections.singletonList(r.body()).iterator());
            }
            var result = new Word(root, bytes, seen.size(), small);
            words.put(root, result);
            bytes = 0;
            return result;
        } finally {
            if (bytes != 0) budget.release(bytes);
        }
    }

    synchronized void release(Word word) {
        if (--word.owners != 0) return;
        words.remove(word.root);
        budget.release(word.bytes);
    }
}
