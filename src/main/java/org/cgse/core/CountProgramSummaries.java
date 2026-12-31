// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.ref.WeakReference;
import java.util.*;

/** Exact ordered programs, including batch boundaries, within one immutable recipe model. */
final class CountProgramSummaries<K> implements AutoCloseable {

    private static final String REUSE = "count_program_reuse";
    private static final int CAPACITY = 16;
    private record Root(PlanStep step) {
        @Override public int hashCode() {
            return step instanceof PlanStep.Batch ? step.hashCode() : System.identityHashCode(step);
        }
        @Override public boolean equals(Object value) {
            return value instanceof Root key && (key.step == step ||
                    step instanceof PlanStep.Batch && step.equals(key.step));
        }
    }
    private record Entry<K>(CountProgramStorage.Word word, SummaryComputation.Fold<K> fold, long bytes) {}

    private final PlanningBudget budget;
    final CountProgramStorage storage;
    private final LinkedHashMap<Root, Entry<K>> entries = new LinkedHashMap<>();
    // A fold normally follows a miss. The writer can skip a second
    // comparison until an insertion changes the index. Never retain a
    // failed candidate or consult this hint to answer a lookup.
    private WeakReference<PlanStep> compared;

    CountProgramSummaries(PlanningBudget budget) {
        this.budget = budget;
        storage = new CountProgramStorage(budget);
    }

    private static boolean indexable(PlanStep program) {
        return !(program instanceof PlanStep.Sequence s) || s.children().size() < CountProgramStorage.MAX_VISITS;
    }

    synchronized SummaryComputation.Fold<K> get(PlanStep program) {
        if (!budget.algorithmEnabled(REUSE)) return null;
        try {
            budget.cacheScan();
            if (entries.isEmpty() || !indexable(program)) return null;
            var entry = find(program, false);
            if (entry == null) {
                if (!budget.yieldRequested() && !(program instanceof PlanStep.Batch)) compared = new WeakReference<>(program);
                return null;
            }
            budget.note(REUSE, "exact_order_and_batch_boundaries; same_request_recipes");
            return entry.fold;
        } catch (RuntimeException failure) {
            storage.failedLookup(REUSE, failure);
            return null;
        }
    }

    // Never recursively hash a plan. Equal children can represent an
    // exponentially larger word. A leased witness usually has this root.
    private Entry<K> find(PlanStep program, boolean retaining) {
        var exact = entries.get(new Root(program));
        if (exact != null || program instanceof PlanStep.Batch) return exact;
        int remaining = CountProgramStorage.MAX_VISITS;
        for (var entry : entries.values()) {
            if (!scan(retaining)) return null;
            var root = entry.word.root;
            if (!similar(root, program)) continue;
            long scratch = 256L + 64L * entry.word.nodes;
            if (!budget.tryReserveSpare(scratch)) continue;
            try {
                var match = new Match(retaining, remaining);
                if (match.same(root, program, 0)) return entry;
                remaining = match.remaining;
                if (remaining <= 0) break;
            } finally { budget.release(scratch); }
        }
        return null;
    }

    private boolean scan(boolean retaining) {
        if (budget.yieldRequested()) return false;
        if (retaining) return budget.tryCacheScan(1);
        budget.cacheScan();
        return true;
    }

    private static boolean similar(PlanStep a, PlanStep b) {
        if (a instanceof PlanStep.Batch) return a.equals(b);
        if (a instanceof PlanStep.Repeat x && b instanceof PlanStep.Repeat y) return x.times() == y.times();
        return a instanceof PlanStep.Sequence x && b instanceof PlanStep.Sequence y &&
                x.children().size() == y.children().size();
    }

    // A different sharing layout may still be equal. Recheck a new
    // partner within the one traversal allowance shared by all entries.
    private final class Match {
        final IdentityHashMap<PlanStep, PlanStep> paired = new IdentityHashMap<>();
        final boolean retaining;
        int remaining;

        Match(boolean retaining, int remaining) {
            this.retaining = retaining;
            this.remaining = remaining;
        }

        boolean same(PlanStep a, PlanStep b, int depth) {
            if (depth > CountProgramStorage.MAX_DEPTH || remaining-- <= 0 || !scan(retaining)) return false;
            if (a == b || b != null && paired.get(a) == b) return true;
            if (!similar(a, b)) return false;
            if (a instanceof PlanStep.Batch) return true;
            if (a instanceof PlanStep.Sequence x && b instanceof PlanStep.Sequence y) {
                for (int i = 0; i < x.children().size(); i++)
                    if (!same(x.children().get(i), y.children().get(i), depth + 1)) return false;
            } else if (a instanceof PlanStep.Repeat x && b instanceof PlanStep.Repeat y) {
                if (!same(x.body(), y.body(), depth + 1)) return false;
            } else return false;
            paired.put(a, b);
            return true;
        }
    }

    synchronized void put(PlanStep program, SummaryComputation.Fold<K> fold) {
        if (budget.algorithmEnabled(REUSE) && indexable(program))
            budget.prepareCache(REUSE, () -> retain(program, fold));
    }

    private void retain(PlanStep program, SummaryComputation.Fold<K> fold) {
        if (!budget.tryCacheScan(1)) return;
        if ((compared == null || !compared.refersTo(program)) && find(program, true) != null) return;
        if (budget.yieldRequested()) return;
        var summary = fold.summary();
        long values = summary.required().size() + (long) summary.delta().size() + summary.peak().size();
        long bytes = 256L + (fold.executions().bitLength() + 7L) / 8 + 384L * values;
        long room = budget.availableBytes() / CAPACITY;
        if (bytes > room || values > Integer.MAX_VALUE || !budget.tryCacheScan((int) values)) return;
        int scanned = 0;
        for (var amounts : List.of(summary.required(), summary.delta(), summary.peak()))
            for (var amount : amounts.values()) {
                if ((++scanned & 255) == 0) {
                    budget.checkpoint();
                    if (budget.yieldRequested()) return;
                }
                bytes += (amount.bitLength() + 7L) / 8;
            }
        if (bytes > room || !budget.tryReserveSpare(bytes)) return;
        CountProgramStorage.Word word = null;
        try {
            word = storage.retain(program, true, room - bytes);
            if (word == null) return;
            entries.put(new Root(program), new Entry<>(word, fold, bytes));
            compared = null;
            bytes = 0;
            if (entries.size() > CAPACITY) removeFirst();
        } finally {
            if (bytes != 0) {
                if (word != null) storage.release(word);
                budget.release(bytes);
            }
        }
    }

    private void removeFirst() {
        var oldest = entries.values().iterator();
        var entry = oldest.next();
        oldest.remove();
        storage.release(entry.word);
        budget.release(entry.bytes);
    }

    synchronized void trim(long request) {
        while (!entries.isEmpty() && budget.shortage(request) > 0) {
            budget.cacheScan();
            removeFirst();
        }
    }

    @Override
    public synchronized void close() {
        compared = null;
        while (!entries.isEmpty()) removeFirst();
    }
}
