// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Request-scoped, exclusively leased fixed-multiset work; never a negative result cache. */
final class CountScheduleContinuations<K> implements AutoCloseable, PlanningBudget.Reclaimable {

    private static final String REUSE = "count_schedule_reuse";
    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final Deque<CountSchedule<K>> paused = new ArrayDeque<>();
    private final LinkedHashMap<Counts, Witness> witnesses = new LinkedHashMap<>();
    final CountProgramSummaries<K> programs;

    private record Witness(CountProgramStorage.Word word, long bytes) {}

    // A lookup borrows the caller's vector for one synchronous read. Only
    // a frozen sparse key can enter the map. Equal support size plus exact
    // values at every stored index excludes any extra non-zero coordinate.
    private record Counts(int hash, int size, int[] indices, BigInteger[] values, long bytes) {
        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object value) {
            if (!(value instanceof Counts other) || size != other.size || hash != other.hash) return false;
            if (indices == null && other.indices != null) return other.matches(values);
            if (indices != null && other.indices == null) return matches(other.values);
            return Arrays.equals(indices, other.indices) && Arrays.equals(values, other.values);
        }

        private boolean matches(BigInteger[] vector) {
            for (int i = 0; i < size; i++) if (!values[i].equals(vector[indices[i]])) return false;
            return true;
        }

        Counts snapshot(BitSet support, PlanningBudget budget) {
            int[] positions = new int[size];
            BigInteger[] selected = new BigInteger[size];
            int n = 0;
            for (int i = support.nextSetBit(0); i >= 0; i = support.nextSetBit(i + 1)) {
                if ((n & 255) == 0) budget.checkpoint();
                positions[n] = i;
                selected[n++] = values[i];
            }
            return new Counts(hash, size, positions, selected, bytes);
        }
    }

    CountScheduleContinuations(RecipeCountModel<K> model, PlanningBudget budget) {
        this.model = model;
        this.budget = budget;
        programs = new CountProgramSummaries<>(budget);
    }

    CountSchedule<K> acquire(BigInteger[] counts) {
        try {
            synchronized (this) {
                budget.cacheScan();
                for (var iterator = paused.iterator(); iterator.hasNext();) {
                    CountSchedule<K> result = iterator.next();
                    if (!result.sameCounts(counts)) {
                        if (budget.yieldRequested()) break;
                        continue;
                    }
                    budget.note(REUSE, "resumed; exact_original_counts; same_request_model");
                    iterator.remove();
                    return result;
                }
            }
        } catch (RuntimeException failure) {
            programs.storage.failedLookup(REUSE, failure);
        }
        // Allocation can ask a parent scope to reclaim memory. Never hold
        // the shared lease lock across that callback.
        return new CountSchedule<>(model, counts, budget).retainWitnessForAssembly();
    }

    synchronized boolean retain(CountSchedule<K> schedule) {
        budget.cacheScan();
        if (!schedule.resumableIn(model, budget)) return false;
        for (var prior : paused) {
            budget.cacheScan();
            if (prior == schedule) return true;
        }
        // Leases are removed on acquisition, so parallel workers never mutate
        // one continuation concurrently. Reservations remain with the owner.
        paused.add(schedule);
        budget.note(REUSE, "paused; same_request_continuation");
        return true;
    }

    synchronized boolean hasPending() {
        return !paused.isEmpty();
    }

    /** Exclusive FIFO lease, even when no second strategy repeats these counts. */
    synchronized CountSchedule<K> takePending() {
        if (paused.isEmpty()) return null;
        budget.cacheScan();
        budget.note(REUSE, "resumed_without_duplicate; same_request_model");
        return paused.removeFirst();
    }

    @Override
    public void trim(long request, PlanningBudget.Pressure level) {
        if (level == PlanningBudget.Pressure.CACHE) {
            programs.trim(request);
            return;
        }
        // There is no lossless compact representation of a physical search.
        // Only a required reservation may retire it. Drop optional copies of
        // already published programs first, then only unleased FIFO entries.
        if (level != PlanningBudget.Pressure.RETIRE) return;
        synchronized (this) {
            var it = witnesses.values().iterator();
            while (it.hasNext() && budget.shortage(request) > 0) {
                budget.cacheScan();
                release(it.next());
                it.remove();
            }
            while (!paused.isEmpty() && budget.shortage(request) > 0) {
                budget.cacheScan();
                paused.removeFirst().close();
            }
        }
    }

    @Override
    public synchronized void close() {
        paused.forEach(CountSchedule::close);
        paused.clear();
        witnesses.values().forEach(this::release);
        witnesses.clear();
        programs.close();
    }

    private void release(Witness witness) {
        programs.storage.release(witness.word);
        budget.release(witness.bytes);
    }

    synchronized PlanStep witness(BigInteger[] counts) {
        if (!budget.algorithmEnabled(REUSE)) return null;
        try {
            budget.cacheScan();
            if (witnesses.isEmpty() || counts.length != model.recipes.size()) return null;
            var key = key(counts, null);
            if (key == null) return null;
            var result = witnesses.get(key);
            if (result == null) return null;
            budget.note(REUSE, "positive_program; same_request_model; assembly_and_verification_required");
            return result.word.root;
        } catch (RuntimeException failure) {
            programs.storage.failedLookup(REUSE, failure);
            return null;
        }
    }

    private Counts key(BigInteger[] counts, BitSet support) {
        int hash = 1, size = 0;
        long bytes = 256;
        for (int i = 0; i < counts.length; i++) {
            if ((i & 63) == 0) {
                if (i != 0 && budget.yieldRequested()) return null;
                int block = Math.min(64, counts.length - i);
                if (support == null) budget.cacheScans(block);
                else if (!budget.tryCacheScan(block)) return null;
            }
            var count = counts[i];
            // Only plain immutable integers can be retained or used for a hit.
            if (count == null || count.getClass() != BigInteger.class || count.signum() < 0) return null;
            if (count.signum() == 0) continue;
            if (support != null) {
                if (model.recipes.get(i).batchSensitiveInputs()) return null;
                support.set(i);
                bytes += 80L + (count.bitLength() + 7L) / 8;
            }
            // Never walk all limbs for a filter. Counts.matches still
            // compares the entire immutable value after a collision.
            size++;
            hash = 31 * (31 * hash + i) + 31 * count.bitLength() + count.intValue();
        }
        return new Counts(hash, size, null, counts, bytes);
    }

    synchronized void remember(BigInteger[] counts, PlanStep program) {
        // Call only after the complete candidate passes seed/force assembly
        // and final verification. A schedulable prefix alone is insufficient.
        if (!budget.algorithmEnabled(REUSE) || counts.length != model.recipes.size()) return;
        try {
            rememberWithinBudget(counts, program);
        } catch (PlanningBudget.Exhausted exhausted) {
            // Optional reuse cannot discard an already verified witness. The
            // shared budget stays exhausted, stopping any later mandatory work.
            budget.note(REUSE, "verified_witness_cache_declined; " + exhausted.limit());
        } catch (RuntimeException fault) {
            PlanRetention.secondaryFailure(budget, REUSE, fault);
        }
    }

    private void rememberWithinBudget(BigInteger[] counts, PlanStep program) {
        // Even the sparsest key has to inspect each original column.
        // Refuse an unaffordable copy before consuming the shared remainder.
        long ticks = (long) counts.length * PlanningBudget.Operation.SCAN.ticks;
        if (ticks / PlanningBudget.WORK_SCALE > budget.remainingCachePreparationWork() ||
                !budget.tryCacheScan(1)) return;
        long scratch = 128 + 8L * ((counts.length + 63L) / 64);
        if (!budget.tryReserveSpare(scratch)) return;
        CountProgramStorage.Word word = null;
        boolean owned = false;
        try {
            var support = new BitSet(counts.length);
            var key = key(counts, support);
            if (key == null || witnesses.containsKey(key) || !budget.tryCacheScan(key.size) ||
                    !budget.tryReserveSpare(key.bytes)) return;
            scratch += key.bytes;
            word = programs.storage.retain(program, false, budget.availableBytes());
            if (word == null) return;
            witnesses.put(key.snapshot(support, budget), new Witness(word, key.bytes));
            owned = true;
            scratch -= key.bytes;
        } finally {
            if (!owned && word != null) programs.storage.release(word);
            budget.release(scratch);
        }
    }
}
