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
                         List<CountConflict> conflicts, long terms, long bytes) {}
    private record Snapshot(List<Entry> entries, long terms, long bytes) {}
    private record Matched(Entry entry, Map<Integer, Integer> coordinates,
                           List<ExactLinearProgram.Constraint> assumptions, boolean extended) {

        /** A failed lookup never constructs a new constraint. Restore the
         * actual conflict only after all its supporting rows have matched. */
        List<CountConflict> conflicts(java.util.function.LongConsumer charge) {
            if (coordinates.isEmpty()) return entry.conflicts;
            List<CountConflict> conflicts = new ArrayList<>();
            for (var conflict : entry.conflicts) {
                List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
                for (var row : conflict.assumptions()) rows.add(remap(row, coordinates, charge));
                conflicts.add(new CountConflict(rows));
            }
            return List.copyOf(conflicts);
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
            return new Matched(entry, coordinates, List.copyOf(support), extended);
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

    <K> List<CountConflict> reuse(RecipeCountModel<K> model, PlanningBudget budget) {
        var snapshot = retained;
        List<CountConflict> result = List.of();
        // A reader may finish an immutable snapshot after a writer evicts it.
        // Charge that pinned lifetime to this request, never resurrect the entry.
        long bytes = snapshot.bytes + 512L + 128L * (model.recipes.size() + (long) model.constraints.size());
        boolean pinned = !snapshot.entries.isEmpty() && budget.tryReserveSpare(bytes);
        try {
            budget.cacheScan();
            if (pinned) result = reuseChecked(snapshot, model, budget);
        } finally {
            if (pinned) budget.release(bytes);
        }
        synchronized (this) {
            if (result.isEmpty()) misses++; else hits++;
        }
        return result;
    }

    private <K> List<CountConflict> reuseChecked(Snapshot snapshot, RecipeCountModel<K> model, PlanningBudget budget) {
        var matching = new Matching(model, budget::cacheScans);
        Matched extension = null;
        for (var entry : snapshot.entries) {
            var matched = matching.match(entry, extension == null);
            if (matched == null) continue;
            if (matched.extended) {
                extension = matched;
                continue;
            }
            var conflicts = matched.conflicts(budget::charge);
            // Every retained parent matches a COMPLETE current row. A new
            // producer changes that row's left side and cannot be ignored.
            budget.exportProof(sink -> sink.addCertificate("reused_count_support", model.recipes.size(),
                    matched.assumptions, conflicts, null, false));
            budget.note("count_session", "reused_cores=" + conflicts.size() + "; assumptions_rechecked; support=" + entry.columns.size());
            return conflicts;
        }
        return extension == null ? List.of() : revalidate(model, extension, budget);
    }

    private static List<CountConflict> revalidate(RecipeCountModel<?> model, Matched extension,
                                                   PlanningBudget budget) {
        long bytes = 1024L + 128L * model.recipes.size();
        for (var row : extension.assumptions) bytes += 256L * (1L + row.terms().size());
        if (!budget.tryReserveSpare(bytes)) return List.of();
        try {
            var conflicts = extension.conflicts(budget::charge);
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

    <K> void remember(RecipeCountModel<K> model, List<CountConflict> conflicts, PlanningBudget budget) {
        if (conflicts.isEmpty() || !prepare()) return;
        try {
            // Preparation is owned by the compiler. Check the actual
            // dimensions before constructing replay indices or certificates.
            long bytes = workspace(model, budget);
            if (bytes > PREPARATION_BYTES) return;
            Set<String> ids = new HashSet<>();
            for (var recipe : model.recipes) if (!ids.add(recipe.id())) return;
            var proposed = new ArrayList<CountConflict>();
            candidates: for (var conflict : conflicts) {
                retainCharge(budget, 1L + conflict.assumptions().size());
                long cost = 256L;
                for (var row : conflict.assumptions()) cost += 512L * (1L + row.terms().size());
                if (cost > PREPARATION_BYTES - bytes) continue;
                // Execution or support indicators have no persistent model
                // coordinate. Do not materialize an untrusted BitSet index.
                for (var row : conflict.assumptions()) {
                    retainCharge(budget, row.terms().size());
                    for (int id : row.terms().keySet())
                        if (id < 0 || id >= model.recipes.size()) continue candidates;
                }
                bytes += cost;
                proposed.add(conflict);
            }
            if (proposed.isEmpty() || duplicate(model, proposed, budget)) return;

            var previous = retained;
            retainCharge(budget, 1L + previous.entries.size());
            var entry = prove(model, proposed, budget);
            if (entry == null || entry.bytes > RESIDENT_BYTES) return;
            List<Entry> entries = new ArrayList<>();
            entries.add(entry);
            long totalTerms = entry.terms, totalBytes = entry.bytes, removed = 0;
            boolean full = false;
            for (var old : previous.entries) {
                if (old.columns.equals(entry.columns) && old.assumptions.equals(entry.assumptions) &&
                        entry.conflicts.containsAll(old.conflicts)) continue;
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
            // Unadmitted optional writes leave older immutable entries intact.
        } finally {
            synchronized (this) { preparing = false; }
        }
    }

    private static long workspace(RecipeCountModel<?> model, PlanningBudget budget) {
        retainCharge(budget, model.recipes.size() + (long) model.constraints.size());
        long terms = 0;
        for (var row : model.constraints) terms += row.terms().size();
        return 1024L + 128L * model.recipes.size() + 256L * model.constraints.size() + 256L * terms;
    }
    private synchronized boolean prepare() {
        if (preparing) return false;
        preparing = true;
        return true;
    }

    private boolean duplicate(RecipeCountModel<?> model, List<CountConflict> conflicts, PlanningBudget budget) {
        var snapshot = retained;
        if (snapshot.entries.isEmpty()) return false;
        var matching = new Matching(model, units -> retainCharge(budget, units));
        retainCharge(budget, conflicts.size());
        for (var entry : snapshot.entries) {
            var matched = matching.match(entry, false);
            if (matched == null) continue;
            retainCharge(budget, conflicts.size());
            if (matched.conflicts(units -> retainCharge(budget, units)).containsAll(conflicts)) return true;
        }
        return false;
    }

    private static Entry prove(RecipeCountModel<?> model, List<CountConflict> proposed, PlanningBudget budget) {
        int variables = model.recipes.size();
        BitSet involved = new BitSet(variables);
        for (var conflict : proposed) for (var row : conflict.assumptions())
            for (int id : row.terms().keySet()) involved.set(id);
        // Start with the cheap material rows incident on a proposed
        // exclusion. They are sufficient only if independent replay agrees.
        var support = model.constraints;
        List<ExactLinearProgram.Constraint> adjacent = new ArrayList<>();
        if (!involved.isEmpty()) for (var row : support) {
            retainCharge(budget, row.terms().size());
            if (row.terms().keySet().stream().anyMatch(involved::get)) adjacent.add(row);
        }
        if (!adjacent.isEmpty() && adjacent.size() < support.size() &&
                certifies(variables, adjacent, proposed, budget)) {
            support = adjacent;
        } else if (!certifies(variables, support, proposed, budget)) {
            // Scheduling-only exclusions may accompany arithmetic facts.
            // Keep a verified prefix and test the next exclusion against it.
            List<CountConflict> accepted = new ArrayList<>();
            var rows = support.stream().map(CountProof::row).toList();
            for (var conflict : proposed) {
                accepted.add(conflict);
                if (!valid(certificate("persistent_count_assumptions", variables, rows, accepted, budget), budget))
                    accepted.remove(accepted.size() - 1);
            }
            if (accepted.isEmpty()) return null;
            proposed = accepted;
        }
        // Prepay the upper bound for capture before optional minimization.
        // An interruption here must not erase a usable verified support.
        for (var row : support) retainCharge(budget, 1L + 2L * row.terms().size());
        for (var conflict : proposed) for (var row : conflict.assumptions())
            retainCharge(budget, 1L + 2L * row.terms().size());
        try {
            for (int at = support.size() - 1; at >= 0; at--) {
                retainCharge(budget, support.size());
                var trial = new ArrayList<>(support);
                trial.remove(at);
                if (certifies(variables, trial, proposed, budget)) support = trial;
            }
        } catch (Stop exhausted) {
            // The last independently verified support is still valid.
        }
        return capture(model, support, proposed);
    }

    private static boolean certifies(int variables, List<ExactLinearProgram.Constraint> rows,
                                     List<CountConflict> conflicts, PlanningBudget budget) {
        for (var row : rows) retainCharge(budget, 1L + row.terms().size());
        return valid(certificate("retained_support_check", variables, rows.stream().map(CountProof::row).toList(),
                conflicts, budget), budget);
    }

    private static boolean valid(CountProof.Certificate proof, PlanningBudget budget) {
        return CountProof.verify(proof, budget.remainingCachePreparationWork(), units -> retainCharge(budget, units))
                == CountProof.Verdict.VERIFIED;
    }

    private static Entry capture(RecipeCountModel<?> model, List<ExactLinearProgram.Constraint> support,
                                 List<CountConflict> conflicts) {
        BitSet used = new BitSet(model.recipes.size());
        for (var row : support) {
            for (int id : row.terms().keySet()) used.set(id);
        }
        for (var conflict : conflicts) for (var row : conflict.assumptions()) {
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
        for (var conflict : conflicts) for (var row : conflict.assumptions())
            bytes += 512L * (1L + row.terms().size()) + magnitudes(row);
        return new Entry(model.recipes.size(), List.copyOf(columns), List.copyOf(support), List.copyOf(conflicts), terms, bytes);
    }

    private static long magnitudes(ExactLinearProgram.Constraint row) {
        long bytes = (row.upper().bitLength() + 7L) / 8;
        for (var a : row.terms().values()) bytes += (a.bitLength() + 7L) / 8;
        return bytes;
    }

    private static ExactLinearProgram.Constraint remap(ExactLinearProgram.Constraint row, Map<Integer, Integer> coordinates,
                                                       java.util.function.LongConsumer charge) {
        charge.accept(1L + row.terms().size());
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

    private static CountProof.Certificate certificate(String scope, int variables, List<CountProof.Row> rows,
                                                       List<CountConflict> conflicts, PlanningBudget budget) {
        retainCharge(budget, 1L + variables + conflicts.size());
        for (var conflict : conflicts) for (var row : conflict.assumptions())
            retainCharge(budget, 1L + row.terms().size());
        return new CountProof.Certificate(scope, variables, rows,
                conflicts.stream().map(c -> c.assumptions().stream().map(CountProof::row).toList()).toList(), List.of(), false);
    }
}
