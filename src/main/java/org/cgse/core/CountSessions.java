// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Persistent assumptions/learned cores owned by one immutable recipe catalog. */
final class CountSessions {

    private static final long RESIDENT_BYTES = 4L << 20, PREPARATION_BYTES = 4L << 20;

    private record Column(int source, String recipe) {}
    private record Entry(int variables, List<Column> columns, List<ExactLinearProgram.Constraint> assumptions,
                         CountConflict exclusion, long terms, long bytes) {}
    private record Snapshot(List<Entry> entries, long terms, long bytes) {}
    private record Matched(Entry entry, Map<Integer, Integer> coordinates,
                           List<ExactLinearProgram.Constraint> assumptions, boolean extended) {

        /** A failed lookup never constructs a new constraint. Restore the
         * actual conflict only after all its supporting rows have matched. */
        CountConflict conflict(PlanningBudget budget) {
            if (coordinates.isEmpty() || entry.exclusion.assumptions().isEmpty()) return entry.exclusion;
            List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
            for (var row : entry.exclusion.assumptions()) rows.add(remap(row, coordinates, budget));
            return new CountConflict(rows);
        }
    }

    /** Most hot proofs keep their coordinates and need only one or two material rows. */
    private static final class Matching {
        final RecipeCountModel<?> model;
        final java.util.function.IntConsumer scan;
        Map<String, Integer> ids;
        final Map<Map<Integer, BigInteger>, ExactLinearProgram.Constraint> bounds = new HashMap<>();
        int scanned;
        boolean unitZero;

        Matching(RecipeCountModel<?> model, java.util.function.IntConsumer scan) {
            this.model = model; this.scan = scan;
        }

        private Map<Integer, Integer> coordinates(Entry entry) {
            boolean identity = true;
            for (var column : entry.columns) {
                scan.accept(1);
                if (column.source >= model.recipes.size() || !column.recipe.equals(model.recipes.get(column.source).id())) {
                    identity = false; break;
                }
            }
            if (identity) return Map.of();
            if (ids == null) {
                ids = new HashMap<>();
                for (int i = 0; i < model.recipes.size(); i++) {
                    scan.accept(1);
                    if (ids.put(model.recipes.get(i).id(), i) != null) { ids.clear(); break; }
                }
            }
            Map<Integer, Integer> coordinates = new HashMap<>();
            for (var column : entry.columns) {
                scan.accept(1);
                Integer id = ids.get(column.recipe);
                if (id == null) return null;
                coordinates.put(column.source, id);
            }
            return coordinates;
        }

        Matched match(Entry entry, boolean allowExtension) {
            scan.accept(1);
            var coordinates = coordinates(entry);
            if (coordinates == null) return null;
            var support = new LinkedHashSet<ExactLinearProgram.Constraint>();
            boolean extended = false;
            for (var row : entry.assumptions) {
                scan.accept(1);
                scan.accept(row.terms().size());
                var key = coordinates.isEmpty() ? row.terms() : translatedTerms(row, coordinates);
                var current = complete(key, row.upper());
                if (current != null) support.add(current);
                else {
                    if (!allowExtension || !unitZero || model.recipes.size() <= entry.variables ||
                            !extension(key, row.upper(), support)) return null;
                    extended = true;
                }
            }
            // The premises now refer to the current rows. A move outside
            // the guard, or a permutation of equal terms within a row,
            // leaves the exclusion itself ready for direct use.
            if (!coordinates.isEmpty() && unchanged(entry.exclusion, coordinates)) coordinates = Map.of();
            return new Matched(entry, coordinates, List.copyOf(support), extended);
        }

        private boolean unchanged(CountConflict exclusion, Map<Integer, Integer> coordinates) {
            for (var row : exclusion.assumptions()) {
                scan.accept(1);
                for (var term : row.terms().entrySet()) {
                    scan.accept(1);
                    if (!term.getValue().equals(row.terms().get(coordinates.get(term.getKey())))) return false;
                }
            }
            return true;
        }

        private ExactLinearProgram.Constraint complete(Map<Integer, BigInteger> key, BigInteger upper) {
            var current = bounds.get(key);
            if (current != null && current.upper().compareTo(upper) <= 0) return current;
            while (scanned < model.constraints.size()) {
                var next = model.constraints.get(scanned++);
                scan.accept(1);
                scan.accept(next.terms().size());
                if (next.terms().size() == 1 && next.upper().signum() == 0 &&
                        next.terms().containsValue(BigInteger.ONE)) unitZero = true;
                bounds.merge(next.terms(), next, (a, b) -> a.upper().compareTo(b.upper()) <= 0 ? a : b);
                if (next.upper().compareTo(upper) <= 0 && key.equals(next.terms())) return next;
            }
            return null;
        }

        // A larger domain may append terms to a premise. Only consider a
        // replay if each extra column has an explicit x <= 0 axiom. No bound
        // propagation, speculative solve or arithmetic replay on a miss.
        private boolean extension(Map<Integer, BigInteger> key, BigInteger upper,
                                  Set<ExactLinearProgram.Constraint> support) {
            candidates: for (var current : model.constraints) {
                scan.accept(1);
                if (current.terms().size() <= key.size() || current.upper().compareTo(upper) > 0) continue;
                scan.accept(key.size());
                if (!current.terms().entrySet().containsAll(key.entrySet())) continue;
                for (int id : current.terms().keySet()) {
                    scan.accept(1);
                    if (key.containsKey(id)) continue;
                    var zero = bounds.get(Map.of(id, BigInteger.ONE));
                    if (zero == null || zero.upper().signum() != 0) continue candidates;
                }
                support.add(current);
                for (int id : current.terms().keySet()) {
                    scan.accept(1);
                    if (!key.containsKey(id)) support.add(bounds.get(Map.of(id, BigInteger.ONE)));
                }
                return true;
            }
            return false;
        }
    }

    private volatile Snapshot retained = new Snapshot(List.of(), 0, 0);
    private boolean preparing;
    private long hits, misses, evictions;

    private static final class Stop extends RuntimeException {
        Stop() { super(null, null, false, false); }
    }

    private static void retainCharge(PlanningBudget budget, long units) {
        if (!budget.tryCacheCharge(units)) throw new Stop();
    }

    synchronized GraphCompiler.CacheEntry cacheMetrics() {
        var snapshot = retained;
        return new GraphCompiler.CacheEntry(snapshot.entries.size(), snapshot.terms,
                snapshot.bytes + (preparing ? PREPARATION_BYTES : 0), hits, misses, evictions);
    }

    /** A translated guard or extended premise is a proposal until its
     * current coordinates and necessary proof have been reconstructed. */
    final class Replay {
        private final RecipeCountModel<?> model;
        private final Matched matched;

        private Replay(RecipeCountModel<?> model, Matched matched) {
            this.model = model;
            this.matched = matched;
        }

        long bytes() {
            return 256L + matched.entry.bytes + 128L * matched.coordinates.size() + 16L * matched.assumptions.size();
        }

        List<CountConflict> derive(PlanningBudget budget) {
            long setup = 0;
            if (!matched.coordinates.isEmpty())
                for (var row : matched.entry.exclusion.assumptions()) {
                    budget.cacheScan();
                    setup += 1L + row.terms().size();
                }
            if (matched.extended) {
                // Include the first proof operation. The full check can
                // still be incomplete and then licenses no consequence.
                setup += 3L + model.recipes.size();
                for (var row : matched.assumptions) {
                    budget.cacheScan();
                    setup += 1L + row.terms().size();
                }
                for (var row : matched.entry.exclusion.assumptions()) {
                    budget.cacheScan();
                    setup += 1L + row.terms().size();
                }
            }
            if (budget.remainingWork() < setup) return List.of();
            var result = matched.extended ? revalidate(model, matched, budget) : transfer(model, matched, budget);
            synchronized (CountSessions.this) {
                if (result.isEmpty()) misses++; else hits++;
            }
            return result;
        }
    }

    <K> List<CountConflict> reuse(RecipeCountModel<K> model, PlanningBudget budget,
                                  java.util.function.Consumer<Replay> defer) {
        var snapshot = retained;
        List<CountConflict> result = List.of();
        // A reader may finish an immutable snapshot after a writer evicts it.
        // Charge that pinned lifetime to this request, never resurrect the entry.
        long bytes = snapshot.bytes + 512L + 128L * (model.recipes.size() + (long) model.constraints.size());
        boolean pinned = !snapshot.entries.isEmpty() && budget.tryReserveSpare(bytes);
        try {
            budget.cacheScan();
            if (pinned) {
                result = reuseChecked(snapshot, model, budget, defer);
                // A deferred proof has no hit or miss until its own visit.
                if (result == null) return List.of();
            }
        } finally {
            if (pinned) budget.release(bytes);
        }
        synchronized (this) {
            if (result.isEmpty()) misses++; else hits++;
        }
        return result;
    }

    private <K> List<CountConflict> reuseChecked(Snapshot snapshot, RecipeCountModel<K> model, PlanningBudget budget,
                                                java.util.function.Consumer<Replay> defer) {
        var matching = new Matching(model, budget::cacheScans);
        Matched translated = null, extension = null;
        var direct = new ArrayList<Matched>();
        for (var entry : snapshot.entries) {
            var matched = matching.match(entry, extension == null && translated == null && direct.isEmpty());
            if (matched == null) continue;
            if (matched.extended) {
                extension = matched;
                continue;
            }
            // An unconditional contradiction needs no column translation.
            // A newer hint with shifted ids must not spend the last search
            // unit before an already usable receipt has even been read.
            if (entry.exclusion.assumptions().isEmpty()) return transfer(model, matched, budget);
            if (matched.coordinates.isEmpty()) direct.add(matched);
            else if (translated == null) translated = matched;
        }
        if (direct.size() == 1) return transfer(model, direct.get(0), budget);
        if (!direct.isEmpty()) {
            var result = new LinkedHashSet<CountConflict>();
            for (var matched : direct) result.addAll(transfer(model, matched, budget));
            return List.copyOf(result);
        }
        if (translated == null && extension == null) return List.of();
        defer.accept(new Replay(model, translated != null ? translated : extension));
        return null;
    }

    private static List<CountConflict> transfer(RecipeCountModel<?> model, Matched matched, PlanningBudget budget) {
        var conflicts = List.of(matched.conflict(budget));
        budget.exportProof(sink -> sink.addCertificate("reused_count_support", model.recipes.size(),
                matched.assumptions, conflicts, null, false));
        budget.note("count_session", "reused_cores=" + conflicts.size() + "; assumptions_rechecked; support=" +
                matched.entry.columns.size());
        return conflicts;
    }

    private static List<CountConflict> revalidate(RecipeCountModel<?> model, Matched extension,
                                                   PlanningBudget budget) {
        long bytes = 1024L + 128L * model.recipes.size();
        for (var row : extension.assumptions) bytes += 256L * (1L + row.terms().size());
        if (!budget.tryReserveSpare(bytes)) return List.of();
        try {
            var conflicts = List.of(extension.conflict(budget));
            for (var row : extension.assumptions) budget.charge(1L + row.terms().size());
            budget.charge(1L + model.recipes.size() + conflicts.size());
            for (var conflict : conflicts) for (var row : conflict.assumptions())
                budget.charge(1L + row.terms().size());
            var proof = CountProof.certificate("revalidated_count_assumptions", model.recipes.size(),
                    extension.assumptions, conflicts, null, false);
            if (CountProof.replay(proof, budget, CountProof::verify) != CountProof.Verdict.VERIFIED) return List.of();
            budget.exportProof(sink -> sink.add(proof));
            budget.note("count_session", "revalidated_cores=" + conflicts.size() + "; current_model_certificate");
            return conflicts;
        } finally {
            budget.release(bytes);
        }
    }

    /** Store only the evidence already obtained by the arithmetic pass.
     * A raw choice conflict may also be a scheduling failure. It never
     * enters this API, even when the cache has ample preparation room. */
    void remember(RecipeCountModel<?> model, CountBounds.Evidence evidence, PlanningBudget budget) {
        if (evidence == null || !evidence.portable() || !prepare()) return;
        try {
            budget.checkpoint();
            long headers = 1024L + 128L * model.recipes.size() + 256L * model.constraints.size();
            if (headers > PREPARATION_BYTES || budget.remainingCachePreparationWork() == 0) return;
            var conflict = evidence.exclusion();
            if (duplicate(model, conflict, budget)) return;
            long bytes = headers + termStorage(model, budget);
            if (bytes > PREPARATION_BYTES) return;
            var support = evidence.material(model, budget);
            if (support == null) return;
            for (var row : conflict.assumptions()) {
                retainCharge(budget, 1L + row.terms().size());
                bytes += 512L * (1L + row.terms().size());
                if (bytes > PREPARATION_BYTES) return;
                for (int id : row.terms().keySet()) if (id < 0 || id >= model.recipes.size()) return;
            }
            Set<String> ids = new HashSet<>();
            for (var recipe : model.recipes) if (!ids.add(recipe.id())) return;
            var previous = retained;
            retainCharge(budget, 1L + previous.entries.size());
            for (var row : support) retainCharge(budget, 1L + 2L * row.terms().size());
            var entry = capture(model, support, conflict);
            if (entry.bytes > RESIDENT_BYTES) return;
            List<Entry> entries = new ArrayList<>();
            entries.add(entry);
            long totalTerms = entry.terms, totalBytes = entry.bytes, removed = 0;
            boolean full = false;
            for (var old : previous.entries) {
                if (old.columns.equals(entry.columns) && old.assumptions.equals(entry.assumptions) &&
                        entry.exclusion.equals(old.exclusion)) continue;
                if (full || totalBytes + old.bytes > RESIDENT_BYTES) {
                    full = true;
                    removed++;
                    continue;
                }
                entries.add(old); totalTerms += old.terms; totalBytes += old.bytes;
            }
            var next = new Snapshot(List.copyOf(entries), totalTerms, totalBytes);
            budget.checkpoint();
            synchronized (this) {
                retained = next;
                evictions += removed;
            }
        } catch (Stop ignored) {
            // A refused write leaves the previous immutable entries intact.
        } finally {
            synchronized (this) { preparing = false; }
        }
    }

    private static long termStorage(RecipeCountModel<?> model, PlanningBudget budget) {
        retainCharge(budget, model.recipes.size() + (long) model.constraints.size());
        long terms = 0;
        for (var row : model.constraints) terms += row.terms().size();
        return 256L * terms;
    }
    private synchronized boolean prepare() {
        if (preparing) return false;
        preparing = true;
        return true;
    }

    private boolean duplicate(RecipeCountModel<?> model, CountConflict conflict, PlanningBudget budget) {
        var snapshot = retained;
        if (snapshot.entries.isEmpty()) return false;
        var matching = new Matching(model, budget::cacheScans);
        for (var entry : snapshot.entries) {
            budget.cacheScan();
            if (!entry.exclusion.equals(conflict)) continue;
            var matched = matching.match(entry, false);
            if (matched != null && matched.coordinates.isEmpty()) return true;
        }
        return false;
    }


    private static Entry capture(RecipeCountModel<?> model, List<ExactLinearProgram.Constraint> support,
                                 CountConflict conflict) {
        BitSet used = new BitSet(model.recipes.size());
        for (var row : support) {
            for (int id : row.terms().keySet()) used.set(id);
        }
        for (var row : conflict.assumptions()) {
            for (int id : row.terms().keySet()) used.set(id);
        }
        List<Column> columns = new ArrayList<>();
        for (int id = used.nextSetBit(0); id >= 0; id = used.nextSetBit(id + 1)) {
            columns.add(new Column(id, model.recipes.get(id).id()));
        }
        long terms = support.stream().mapToLong(row -> row.terms().size()).sum();
        long bytes = 512L * (terms + columns.size()) + 256L * (support.size() + 1);
        for (var column : columns) bytes += 2L * column.recipe.length();
        for (var row : support) bytes += magnitudes(row);
        for (var row : conflict.assumptions())
            bytes += 512L * (1L + row.terms().size()) + magnitudes(row);
        return new Entry(model.recipes.size(), List.copyOf(columns), List.copyOf(support), conflict, terms, bytes);
    }

    private static long magnitudes(ExactLinearProgram.Constraint row) {
        long bytes = (row.upper().bitLength() + 7L) / 8;
        for (var a : row.terms().values()) bytes += (a.bitLength() + 7L) / 8;
        return bytes;
    }

    private static ExactLinearProgram.Constraint remap(ExactLinearProgram.Constraint row, Map<Integer, Integer> coordinates,
                                                       PlanningBudget budget) {
        budget.charge(1L + row.terms().size());
        return new ExactLinearProgram.Constraint(translatedTerms(row, coordinates), row.upper());
    }

    private static Map<Integer, BigInteger> translatedTerms(ExactLinearProgram.Constraint row,
                                                            Map<Integer, Integer> coordinates) {
        Map<Integer, BigInteger> terms = new TreeMap<>();
        for (var term : row.terms().entrySet()) {
            int id = coordinates.get(term.getKey());
            terms.put(id, term.getValue());
        }
        return terms;
    }

}
