// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountSeparatorOrder.Bucket;

/**
 * Exact bucket elimination over bounded separators. Tables preserve every
 * extendible interface assignment, not just one local choice. Complexity is
 * admitted by induced domain product; large domains never expand per unit.
 */
final class CountSeparator implements CountContinuation.WithProof {
    private static final String TABLE = "count_separator_table";
    private final PlanningBudget.Meter meter = new PlanningBudget.Meter();
    private final List<ExactLinearProgram.Constraint> original;
    private final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    private List<Bucket> buckets = List.of();
    private CountSeparatorOrder layout;
    private boolean recordingLost;
    private int proofClauses;
    private long proofFixes;
    private int[] domains, assignment;
    private BigInteger[] counts;
    private long memory, states, completedTuples;
    private boolean triedInterface, indexable;
    private int cursor, maxSeparator;
    private boolean complete, infeasible;
    private boolean cell, testing;
    private int child;
    private BigInteger[] reconstructed;
    private final CountRowCheck check = new CountRowCheck();
    private CountInterfaceSearch interfaceSearch;

    CountSeparator(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper, PlanningBudget budget) {
        this.original = rows;
        this.budget = budget;
        indexable = budget.algorithmEnabled(TABLE);
        long bytes = baseBytes(lower.length);
        if (budget.tryReserveSpare(bytes)) memory = bytes;
        else complete = true;
        this.lower = complete ? null : lower.clone();
        this.upper = complete ? null : upper.clone();
    }

    static long baseBytes(int columns) { return 1024L + 64L * columns; }

    public boolean step() {
        if (complete) return true;
        budget.checkpoint();
        if (!indexable && !triedInterface) {
            startInterface();
            if (complete) return true;
        }
        try (var ignored = meter.enter(budget);
             var service = interfaceSearch == null ? budget.algorithm(TABLE) : null) {
            if (interfaceSearch != null) {
                budget.relay();
                if (!interfaceSearch.step()) return false;
                counts = interfaceSearch.counts();
                boolean closed = interfaceSearch.infeasible();
                // Local projected certificates do not prove the parent rows.
                if (closed) recordingLost = true;
                interfaceSearch.close();
                interfaceSearch = null;
                if (closed || counts != null || !indexable)
                    return finish(closed, closed ? "interface_infeasible" :
                        counts == null ? "interface_declined" : "interface_witness");
                return false;
            }
            if (assignment == null) return prepare();
            if (cursor == buckets.size()) return reconstruct();
            return evaluate(buckets.get(cursor));
        }
    }

    private boolean prepare() {
        if (layout == null) layout = new CountSeparatorOrder(original, lower, upper, budget);
        switch (layout.prepare()) {
            case PENDING -> {}
            case IMPOSSIBLE -> { return finish(true, "fixed_infeasible"); }
            case TRY_INTERFACE -> startInterface();
            case UNAVAILABLE -> {
                layout.close();
                if (triedInterface) return finish(false, "table_unavailable");
                indexable = false;
                startInterface();
                layout = null;
            }
            case READY -> {
                domains = layout.domains;
                buckets = layout.buckets;
                maxSeparator = layout.maxSeparator;
                states = layout.states;
                assignment = new int[domains.length];
            }
        }
        return complete;
    }

    private void startInterface() {
        triedInterface = true;
        if (CountInterfaceSearch.enabled(budget)) {
            interfaceSearch = layout == null ? new CountInterfaceSearch(original, lower, upper, budget)
                    : new CountInterfaceSearch(layout, budget);
        } else if (!indexable) complete = true;
    }

    private boolean reconstruct() {
        if (reconstructed == null) {
            reconstructed = lower.clone();
            child = buckets.size();
        }
        while (child != 0) {
            budget.charge(1);
            var bucket = buckets.get(--child);
            int value = bucket.get(key(bucket));
            if (value < 0) throw new IllegalStateException("Lost separator reconstruction");
            assignment[bucket.variable] = value;
            reconstructed[bucket.variable] = lower[bucket.variable].add(BigInteger.valueOf(value));
            if (budget.yieldRequested()) return false;
        }
        if (!check.step(original, reconstructed, budget)) return false;
        if (check.failed()) throw new IllegalStateException("Invalid separator witness");
        counts = reconstructed;
        return finish(false, "verified_witness");
    }

    private boolean evaluate(Bucket bucket) {
        if (!cell) {
            budget.charge(1);
            if (bucket.pages != null && !beginCell(bucket)) return finish(false, "table_memory_limit");
            cell = true;
            if (budget.yieldRequested()) return false;
        }
        // Only fully checked values enter the certificate. A slice can
        // end inside the child list or an original inequality.
        int accepted = -1;
        while (bucket.failed < domains[bucket.variable]) {
            if (!testing) {
                budget.charge(1);
                assignment[bucket.variable] = bucket.failed;
                testing = true;
                child = 0;
                if (budget.yieldRequested()) return false;
            }
            boolean legal = true;
            while (child < bucket.children.size()) {
                var dependency = bucket.children.get(child++);
                if (dependency.get(key(dependency)) < 0) {
                    legal = false;
                    break;
                }
                if (budget.yieldRequested()) return false;
            }
            if (legal) {
                if (!check.stepOffsets(bucket.rows, assignment, budget)) return false;
                legal = !check.failed();
                check.reset();
            }
            testing = false;
            if (legal) {
                accepted = bucket.failed;
                break;
            }
            bucket.failed++;
            if (budget.yieldRequested() && bucket.failed < domains[bucket.variable]) return false;
        }
        cell = false;
        if (!recordingLost) {
            long rejected = (long) bucket.failed + (accepted < 0 && bucket.separator.length > 0 ? 1 : 0);
            if (rejected > CountProof.MAX_PROOFS - proofClauses) recordingLost = true;
            else {
                proofClauses += (int) rejected;
                proofFixes += rejected * bucket.separator.length + bucket.failed;
            }
        }
        bucket.failed = 0;
        bucket.put(accepted);
        bucket.cursor++;
        completedTuples++;
        if (bucket.cursor == bucket.states) {
            if (bucket.separator.length == 0 && accepted < 0) return finish(true, "exhaustive_infeasible");
            cursor++;
        }
        return false;
    }

    private boolean beginCell(Bucket bucket) {
        int code = bucket.cursor;
        int page = code / bucket.block;
        if (bucket.pages[page] == null) {
            int size = Math.min(bucket.block, bucket.states - code);
            long bytes = 24L + 4L * size;
            if (!budget.tryReserveSpare(bytes)) return false;
            memory += bytes;
            bucket.pages[page] = new int[size];
        }
        // Reserve the whole array, but price just the current entry,
        // not every cell that might eventually use the page.
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        for (int id : bucket.separator) {
            assignment[id] = code % domains[id];
            code /= domains[id];
        }
        return true;
    }

    private int key(Bucket bucket) {
        int code = 0, scale = 1;
        for (int id : bucket.separator) {
            budget.charge(1);
            code += assignment[id] * scale;
            scale *= domains[id];
        }
        return code;
    }

    private boolean finish(boolean impossible, String reason) {
        complete = true;
        infeasible = impossible;
        // The checked result is already committed. Export only borrows tables
        // owned by this search and never competes for its remaining workspace.
        budget.exportProof(sink -> export(sink, reason));
        budget.note("count_separator", reason + "; width=" + maxSeparator + "; projected_states=" + states + "; work=" + work());
        return true;
    }

    private void export(CountProof.Export sink, String reason) {
        if (recordingLost) { sink.markIncomplete(); return; }
        int bounds = lower.length;
        for (int i = 0; i < lower.length; i++) {
            if (upper[i] != null) bounds++;
            if (lower[i].bitLength() >= 65536 * 8 || upper[i] != null && upper[i].bitLength() >= 65536 * 8) {
                sink.markIncomplete();
                return;
            }
        }
        int rows = original.size() + bounds;
        if (!sink.prepareCertificate(lower.length, rows, proofClauses, original.size() + 2L * lower.length)) return;
        long terms = bounds;
        for (var row : original) {
            if (row.terms().size() > 16384) { sink.markIncomplete(); return; }
            terms += row.terms().size();
        }
        // Match Export.copyRows' admission floor, including two one-term
        // bounds per fixed coordinate. Reject the whole transcript or none.
        long bytes = 192L + 352L * rows + 176L * terms + 96L * proofClauses + 1056L * proofFixes;
        long scans = rows + terms + proofClauses + 2L * proofFixes + (proofClauses == 0 ? 0 : completedTuples);
        if (!sink.prepare(scans, bytes)) return;
        var scope = new ArrayList<CountProof.Row>(rows);
        for (var row : original) {
            if ((scope.size() & 63) == 0) budget.checkpoint();
            scope.add(CountProof.row(row));
        }
        for (int i = 0; i < lower.length; i++) {
            scope.add(new CountProof.Row(Map.of(i, BigInteger.ONE.negate()), lower[i].negate()));
            if (upper[i] != null) scope.add(new CountProof.Row(Map.of(i, BigInteger.ONE), upper[i]));
        }
        var clauses = new ArrayList<List<CountProof.Row>>(proofClauses);
        if (proofClauses != 0) {
            var fixed = new FixedRows(sink, bytes);
            for (var bucket : buckets) for (int code = 0; code < bucket.cursor; code++) {
                if ((code & 63) == 0) budget.checkpoint();
                int first = bucket.get(code);
                // Values were tried in order. -1 denotes a fully rejected
                // tuple only before cursor. Later pages may not even exist.
                if (first != 0 && !append(clauses, fixed, bucket, code,
                        first < 0 ? domains[bucket.variable] : first, first < 0)) return;
            }
            if (clauses.size() != proofClauses) { sink.markIncomplete(); return; }
        }
        sink.add(new CountProof.Certificate("separator:" + reason, lower.length, scope, clauses, List.of(), infeasible));
    }

    private boolean append(List<List<CountProof.Row>> clauses, FixedRows fixed,
                           Bucket bucket, int code, int failures, boolean exhaustive) {
        var prefix = new ArrayList<CountProof.Row>(2 * bucket.separator.length);
        for (int id : bucket.separator) {
            if (!fixed.add(prefix, id, code % domains[id])) return false;
            code /= domains[id];
        }
        for (int value = 0; value < failures; value++) {
            var clause = new ArrayList<CountProof.Row>(prefix.size() + 2);
            clause.addAll(prefix);
            if (!fixed.add(clause, bucket.variable, value)) return false;
            clauses.add(List.copyOf(clause));
        }
        if (exhaustive && !prefix.isEmpty()) clauses.add(List.copyOf(prefix));
        return true;
    }

    private final class FixedRows {
        private final Map<Long, CountProof.Row[]> values = new HashMap<>();
        private final CountProof.Export sink;
        private long bytes;

        FixedRows(CountProof.Export sink, long bytes) {
            this.sink = sink;
            this.bytes = bytes;
        }

        boolean add(List<CountProof.Row> rows, int id, int offset) {
            long key = (long) id << 32 | offset;
            var cache = values.get(key);
            if (cache == null) {
                // Wide domains can have enormous offsets. Bound newly
                // materialized magnitudes before allocating the pair.
                int words = lower[id].bitLength() / 32;
                if (words != 0 && !sink.prepare(0, bytes += 8L * words)) return false;
                var value = lower[id].add(BigInteger.valueOf(offset));
                cache = new CountProof.Row[] {
                    new CountProof.Row(Map.of(id, BigInteger.ONE), value),
                    new CountProof.Row(Map.of(id, BigInteger.ONE.negate()), value.negate())
                };
                values.put(key, cache);
            }
            rows.add(cache[0]);
            rows.add(cache[1]);
            return true;
        }
    }

    public BigInteger[] counts() {
        return counts == null ? null : counts.clone();
    }

    @Override
    public boolean infeasible() {
        return infeasible;
    }

    public long work() { return meter.search(); }
    public long progress() { return completedTuples; }
    public boolean matches(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
        return original.equals(rows) && Arrays.equals(lower, low) && Arrays.equals(upper, high);
    }

    @Override
    public void close() {
        complete = true;
        if (interfaceSearch != null) interfaceSearch.close();
        interfaceSearch = null;
        if (layout != null) layout.close();
        layout = null;
        domains = assignment = null;
        reconstructed = null;
        check.reset();
        buckets = List.of();
        budget.release(memory);
        memory = 0;
    }
}
