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
    // Ordered identifiers let a reader skip evicted or leased entries
    // without retaining their storage across a yield.
    private long serial;
    private final NavigableMap<Long, CountSchedule<K>> paused = new TreeMap<>();
    private final IdentityHashMap<CountSchedule<K>, Long> parked = new IdentityHashMap<>();
    private final NavigableMap<Slot, Witness> witnesses = new TreeMap<>();
    private final Deque<Slot> fifo = new ArrayDeque<>();
    final CountProgramSummaries<K> programs;

    private record Slot(int hash, long id) implements Comparable<Slot> {
        @Override public int compareTo(Slot other) {
            int order = Integer.compare(hash, other.hash);
            return order != 0 ? order : Long.compare(id, other.id);
        }
    }

    private record Witness(Counts key, CountProgramStorage.Word word) {}

    private record Counts(int hash, int size, int[] indices, BigInteger[] values, long bytes) {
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

    boolean retain(CountSchedule<K> schedule) {
        budget.cacheScan();
        synchronized (this) {
            if (!schedule.resumableIn(model, budget)) return false;
            if (parked.containsKey(schedule)) return true;
            paused.put(++serial, schedule);
            parked.put(schedule, serial);
        }
        budget.note(REUSE, "paused; same_request_continuation");
        return true;
    }

    private CountSchedule<K> remove(long id) {
        var schedule = paused.remove(id);
        parked.remove(schedule);
        return schedule;
    }

    synchronized boolean hasPending() {
        return !paused.isEmpty();
    }

    /** Exclusive FIFO lease, even when no second strategy repeats these counts. */
    synchronized CountSchedule<K> takePending() {
        if (paused.isEmpty()) return null;
        budget.cacheScan();
        budget.note(REUSE, "resumed_without_duplicate; same_request_model");
        return remove(paused.firstKey());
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
            while (!fifo.isEmpty() && budget.shortage(request) > 0) {
                budget.cacheScan();
                release(witnesses.remove(fifo.removeFirst()));
            }
            while (!paused.isEmpty() && budget.shortage(request) > 0) {
                budget.cacheScan();
                remove(paused.firstKey()).close();
            }
        }
    }

    @Override
    public synchronized void close() {
        paused.values().forEach(CountSchedule::close);
        paused.clear();
        parked.clear();
        witnesses.values().forEach(this::release);
        witnesses.clear();
        fifo.clear();
        programs.close();
    }

    private void release(Witness witness) {
        programs.storage.release(witness.word);
        budget.release(witness.key.bytes);
    }

    private enum Phase { START, HASH, WORD, QUEUE, LEASE, DONE }

    // The branch owns the vector and this fixed-size cursor until a hit
    // or a complete miss. No table iterator or borrowed entry crosses turns.
    final class Lookup {
        private final BigInteger[] counts;
        private final boolean leases;
        private Phase phase;
        private int column, hash = 1, size;
        private long id, through;
        private PlanStep word;
        private CountSchedule<K> lease;
        private boolean taken;

        private Lookup(BigInteger[] counts, boolean programs, boolean leases) {
            this.counts = counts;
            this.leases = leases;
            phase = programs && budget.algorithmEnabled(REUSE) ? Phase.START : next();
        }

        private Phase next() { return leases ? Phase.QUEUE : Phase.DONE; }

        boolean step() {
            while (phase != Phase.DONE) {
                advance();
                if (phase != Phase.DONE && budget.yieldRequested()) return false;
            }
            return true;
        }

        private void advance() {
            try {
                // Poll cancellation before entering the registry. Hold
                // its lock for at most one coordinate or one transfer.
                budget.cacheScan();
                if (phase == Phase.HASH) hashColumn();
                else synchronized (CountScheduleContinuations.this) {
                    switch (phase) {
                        case START -> {
                            through = serial;
                            if (!witnesses.isEmpty() && counts.length == model.recipes.size()) phase = Phase.HASH;
                            else if (leases) {
                                budget.recordCacheScans(1);
                                queue();
                            } else phase = Phase.DONE;
                        }
                        case WORD -> matchWord();
                        case QUEUE -> queue();
                        case LEASE -> matchLease();
                        default -> throw new IllegalStateException("Inactive schedule lookup");
                    }
                }
            } catch (RuntimeException failure) {
                budget.failedLookup(REUSE, failure);
                phase = phase == Phase.QUEUE || phase == Phase.LEASE ? Phase.DONE : next();
            }
        }

        private void queue() {
            id = column = 0;
            through = serial;
            phase = paused.isEmpty() ? Phase.DONE : Phase.LEASE;
        }

        private void hashColumn() {
            if (column < counts.length) {
                int i = column++;
                var count = counts[i];
                if (!valid(count)) { phase = next(); return; }
                if (count.signum() != 0) {
                    size++;
                    hash = mix(hash, i, count);
                }
            }
            if (column == counts.length) {
                column = 0;
                phase = Phase.WORD;
            }
        }

        private void matchWord() {
            var entry = witnesses.ceilingEntry(new Slot(hash, id));
            if (entry == null || entry.getKey().hash != hash || entry.getKey().id > through) {
                phase = next();
                return;
            }
            // Eviction between visits moves ceilingEntry to a new id.
            if (id != entry.getKey().id) {
                id = entry.getKey().id;
                column = 0;
            }
            var key = entry.getValue().key;
            // Matching cardinality plus every exact stored value excludes
            // both collisions and additional nonzero coordinates.
            if (key.size != size || column < size && !key.values[column].equals(counts[key.indices[column]])) {
                id++;
                column = 0;
            } else if (++column >= size) {
                budget.note(REUSE, "positive_program; same_request_model; assembly_and_verification_required");
                word = entry.getValue().word.root;
                phase = Phase.DONE;
            }
        }

        private void matchLease() {
            var entry = paused.ceilingEntry(id);
            if (entry == null || entry.getKey() > through) {
                phase = Phase.DONE;
                return;
            }
            if (id != entry.getKey()) {
                id = entry.getKey();
                column = 0;
            }
            if (counts.length != model.recipes.size() ||
                    column < counts.length && !entry.getValue().sameCount(counts, column)) {
                id++;
                column = 0;
            } else if (++column >= counts.length) {
                // Match and remove under the same lock. A worker that
                // returns this schedule will receive a fresh identifier.
                budget.note(REUSE, "resumed; exact_original_counts; same_request_model");
                lease = remove(id);
                phase = Phase.DONE;
            }
        }

        PlanStep word() { return word; }

        boolean miss() { return phase == Phase.DONE && word == null && lease == null; }

        String service() {
            return phase == Phase.START || phase == Phase.HASH || phase == Phase.WORD ? REUSE : "count_schedule";
        }

        CountSchedule<K> takeSchedule() {
            if (phase != Phase.DONE || word != null || !leases || taken)
                throw new IllegalStateException("No schedule request");
            taken = true;
            if (lease == null) return new CountSchedule<>(model, counts, budget).retainWitnessForAssembly();
            var result = lease;
            lease = null;
            return result;
        }
    }

    Lookup lookup(BigInteger[] counts) {
        var query = new Lookup(counts, true, true);
        // Inspect both empty tables on admission. There is no matching
        // service to schedule until a word or a live lease is present.
        query.advance();
        return query;
    }

    // Standalone probes have no queue owner. Branches use lookup() so a
    // short grant never authorizes cold scheduling after a partial match.
    PlanStep witness(BigInteger[] counts) {
        var query = new Lookup(counts, true, false);
        return query.step() ? query.word() : null;
    }

    CountSchedule<K> acquire(BigInteger[] counts) {
        var query = new Lookup(counts, false, true);
        return query.step() ? query.takeSchedule() : null;
    }

    private static boolean valid(BigInteger count) {
        return count != null && count.getClass() == BigInteger.class && count.signum() >= 0;
    }

    private static int mix(int hash, int i, BigInteger count) {
        return 31 * (31 * hash + i) + 31 * count.bitLength() + count.intValue();
    }

    private Counts key(BigInteger[] counts, BitSet support) {
        int hash = 1, size = 0;
        long bytes = 256;
        for (int i = 0; i < counts.length; i++) {
            if ((i & 63) == 0) {
                if (i != 0 && budget.yieldRequested()) return null;
                int block = Math.min(64, counts.length - i);
                if (!budget.tryCacheScan(block)) return null;
            }
            var count = counts[i];
            // Only plain immutable integers can be retained or used for a hit.
            if (!valid(count)) return null;
            if (count.signum() == 0) continue;
            if (model.recipes.get(i).batchSensitiveInputs()) return null;
            support.set(i);
            bytes += 80L + (count.bitLength() + 7L) / 8;
            size++;
            hash = mix(hash, i, count);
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
            if (key == null || !novel(key) || !budget.tryCacheScan(key.size) ||
                    !budget.tryReserveSpare(key.bytes)) return;
            scratch += key.bytes;
            word = programs.storage.retain(program, false, budget.availableBytes());
            if (word == null) return;
            var slot = new Slot(key.hash, ++serial);
            witnesses.put(slot, new Witness(key.snapshot(support, budget), word));
            fifo.add(slot);
            owned = true;
            scratch -= key.bytes;
        } finally {
            if (!owned && word != null) programs.storage.release(word);
            budget.release(scratch);
        }
    }

    private boolean novel(Counts key) {
        for (var entry : witnesses.tailMap(new Slot(key.hash, 0)).entrySet()) {
            if (entry.getKey().hash != key.hash) break;
            var prior = entry.getValue().key;
            if (key.size != prior.size) continue;
            int i = 0;
            while (i < key.size) {
                if (budget.yieldRequested() || !budget.tryCacheScan(1)) return false;
                if (!prior.values[i].equals(key.values[prior.indices[i]])) break;
                i++;
            }
            if (i == key.size) return false;
        }
        return true;
    }
}
