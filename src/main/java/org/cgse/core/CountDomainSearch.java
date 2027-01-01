// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Small finite integer domains encoded by ordered bound literals x >= lower+k,
 * as in CP/SAT order encodings. The primary service can also solve the
 * unchanged box with lazy bounds when the literal representation cannot fit.
 * A learning-rate companion is meaningful only on the Boolean encoding.
 */
final class CountDomainSearch implements CountContinuation.WithProof, CountCursor.Learning {
    private static final long TABLES = 2048;
    private static final long ROW = 192;
    private static final long TERM = 128;
    private static final long LINK = 96; // Constraint and a pair of primitive coordinates.
    private static final long REFERENCE = Long.BYTES;
    private static final BigInteger MINUS_ONE = BigInteger.ONE.negate();

    private static final String LAZY = "count_domain_lazy";
    private static final String SYMMETRY = "count_domain_symmetry";
    private final CountCdcl.Branching branching;
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();

    private final List<ExactLinearProgram.Constraint> original;
    private final BigInteger[] lower, upper;
    private final PlanningBudget budget;
    private int[] start, width, owner;
    private Encoding encoding;
    private final CountMapping.Archive learned;
    private CountCdcl search;
    private CountLcg lazy;
    private CountSymmetry symmetry;
    private BigInteger[] counts;
    private long memory, work;
    private boolean complete, infeasible;

    CountDomainSearch(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                      PlanningBudget budget) {
        this(rows, lower, upper, budget, CountCdcl.Branching.ACTIVITY);
    }

    CountDomainSearch(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                      PlanningBudget budget, CountCdcl.Branching branching) {
        original = rows;
        this.lower = lower;
        this.upper = upper;
        this.budget = budget;
        this.branching = branching;
        learned = new CountMapping.Archive(budget);
        // The source map exists even if most columns are fixed. The order
        // encoding itself is priced using its nonzero widths, below.
        long index = 64L + 16L * lower.length;
        if (!budget.tryReserve(index)) { complete = true; return; }
        memory = index;
        long before = budget.threadSearchTicks();
        try {
            start = new int[lower.length];
            width = new int[lower.length];
            int variables = 0, links = 0;
            for (int i = 0; i < lower.length; i++) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                start[i] = variables;
                if (lower[i].equals(upper[i])) continue;
                BigInteger span = upper[i] == null ? null : upper[i].subtract(lower[i]);
                if (span != null && span.signum() < 0) {
                    complete = true;
                    return;
                }
                if (span == null || span.bitLength() > 31 || span.intValue() > Integer.MAX_VALUE - variables) {
                    compact();
                    return;
                }
                width[i] = span.intValueExact();
                variables += width[i];
                links += width[i] - 1;
            }
            // Every adjacent pair of ordered literals adds one two-term row.
            // Size and price the matrix actually handed to the PB solver.
            if (links > Integer.MAX_VALUE - 8L - rows.size()) { compact(); return; }
            int encodedRows = rows.size() + links;
            if (!CountCdcl.supportsShape(variables, encodedRows, 0)) {
                compact();
                return;
            }
            long terms = 0;
            for (var row : rows) for (int id : row.terms().keySet()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                terms += width[id];
            }
            long pb = CountCdcl.workspace(variables, encodedRows, terms + 2L * links);
            // Preflight the entire overlap, but a suspended encoder owns only the
            // index arrays and its materialized prefix. Bounds point to ZERO/ONE.
            long tables = TABLES + Integer.BYTES * (long) variables + REFERENCE * encodedRows;
            long bytes = tables + LINK * links + ROW * rows.size() + 2 * REFERENCE * variables;
            if (pb == Long.MAX_VALUE || terms > (Long.MAX_VALUE - bytes) / TERM ||
                    pb > budget.availableBytes() - (bytes + TERM * terms)) {
                compact();
                return;
            }
            if (!grow(tables)) return;
            owner = new int[variables];
            encoding = new Encoding(encodedRows);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally { work += charges.addSearch(budget, before); }
    }

    private boolean grow(long bytes) {
        if (!budget.tryReserveSpare(bytes)) {
            // Another frontier may have grown since preflight. Never take
            // its checkpoint to finish this optional encoding.
            compact();
            return false;
        }
        memory += bytes;
        return true;
    }

    private void compact() {
        releaseEncoding();
        // All ordering policies become the same lazy solver without literals.
        // Keep the original domain owner. The independent LCG roots retain
        // their own minimization and integer relaxation settings.
        if (branching != CountCdcl.Branching.ACTIVITY || !budget.algorithmEnabled(LAZY)) {
            complete = true;
            return;
        }
        try (var leaf = budget.algorithm(LAZY)) {
            lazy = new CountLcg(original, lower, upper, budget);
        }
    }

    private void releaseEncoding() {
        if (search != null) search.close();
        search = null;
        encoding = null;
        start = width = owner = null;
        budget.release(memory);
        memory = 0;
    }

    // A single variable can expand into thousands of bound literals.
    // Retain both the implication cursor and the partially translated row.
    private final class Encoding {
        final List<ExactLinearProgram.Constraint> rows;
        int column, row, offset;
        BigInteger bound;
        ExactLinearProgram.RowBuilder entries;
        Iterator<Map.Entry<Integer, BigInteger>> terms;
        Map.Entry<Integer, BigInteger> term;

        Encoding(int rowCount) {
            rows = new ArrayList<>(rowCount);
        }

        void advance() {
            while (column < width.length) {
                if (offset == width[column]) { offset = 0; column++; continue; }
                budget.charge(1);
                int id = start[column] + offset++;
                owner[id] = column;
                if (offset > 1) {
                    if (!grow(LINK)) return;
                    rows.add(ExactLinearProgram.Constraint.pair(id - 1, MINUS_ONE, id, BigInteger.ONE, BigInteger.ZERO));
                }
                if (budget.yieldRequested()) return;
            }
            while (row < original.size()) {
                if (terms == null) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    if (!grow(ROW)) return;
                    terms = original.get(row).terms().entrySet().iterator();
                    bound = original.get(row).upper();
                    entries = new ExactLinearProgram.RowBuilder();
                }
                while (term != null || terms.hasNext()) {
                    if (term == null) {
                        term = terms.next();
                        budget.charge(1);
                        bound = bound.subtract(term.getValue().multiply(lower[term.getKey()]));
                    }
                    int id = term.getKey();
                    while (offset < width[id]) {
                        budget.charge(1);
                        if (!grow(TERM)) return;
                        entries.add(start[id] + offset++, term.getValue());
                        if (budget.yieldRequested()) return;
                    }
                    offset = 0;
                    term = null;
                    if (budget.yieldRequested()) return;
                }
                rows.add(entries.build(bound));
                terms = null;
                entries = null;
                row++;
                if (budget.yieldRequested()) return;
            }
            if (!grow(2 * REFERENCE * owner.length)) return;
            var low = new BigInteger[owner.length];
            var high = new BigInteger[owner.length];
            Arrays.fill(low, BigInteger.ZERO);
            Arrays.fill(high, BigInteger.ONE);
            search = new CountCdcl(rows, low, high, budget, branching);
            encoding = null;
        }
    }

    public boolean step() {
        if (complete) return true;
        long before = budget.threadSearchTicks();
        try (var scope = budget.retained(learned)) { return advance(); }
        finally { work += charges.addSearch(budget, before); }
    }

    private boolean advance() {
        if (encoding != null) { encoding.advance(); return false; }
        if (symmetry != null) try (var leaf = budget.algorithm(SYMMETRY)) {
            if (!symmetry.step()) return false;
            counts = symmetry.counts();
            infeasible = symmetry.infeasible();
            symmetry.close();
            symmetry = null;
            complete = true;
            // Clauses using lex leaders are scoped to the canonical view.
            // They must never enter the original execution-conflict pool.
            return true;
        }
        if (lazy != null) try (var leaf = budget.algorithm(LAZY)) {
            if (!lazy.step()) return false;
            counts = lazy.counts();
            infeasible = lazy.infeasible();
            if (counts == null && !infeasible && !learned.collect(lazy, lazy::learnedConflicts, null)) return false;
            lazy.close();
            lazy = null;
            complete = true;
            return true;
        }
        if (!search.step()) return false;
        var binary = search.counts();
        infeasible = search.infeasible();
        if (binary != null) {
            var decoded = lower.clone();
            for (int i = 0; i < lower.length; i++) for (int k = 0; k < width[i]; k++) {
                budget.charge(1);
                if (k > 0 && binary[start[i] + k].compareTo(binary[start[i] + k - 1]) > 0) throw new IllegalStateException("Nonmonotone order encoding");
                decoded[i] = decoded[i].add(binary[start[i] + k]);
            }
            for (int i = 0; i < decoded.length; i++) if (decoded[i].compareTo(lower[i]) < 0 || upper[i] != null && decoded[i].compareTo(upper[i]) > 0)
                throw new IllegalStateException("Integer encoding violates original domain");
            for (var row : original) {
                BigInteger sum = BigInteger.ZERO;
                for (var term : row.terms().entrySet()) {
                    budget.charge(1);
                    sum = sum.add(term.getValue().multiply(decoded[term.getKey()]));
                }
                if (sum.compareTo(row.upper()) > 0) throw new IllegalStateException("Integer encoding violates original row");
            }
            counts = decoded;
        }
        // Learned clauses are for continuing an unresolved search. Once
        // a checked point is available, yield it before optional mapping.
        if (counts == null && !infeasible &&
                !learned.literals(search, search::learnedConflicts, this::decode)) return false;
        if (counts == null && !infeasible && branching == CountCdcl.Branching.ACTIVITY &&
                owner.length == lower.length && budget.algorithmEnabled(SYMMETRY)) {
            // Mapped conflicts are now owned by the archive. Free the order
            // matrix before admitting a replacement on original coordinates.
            releaseEncoding();
            try (var leaf = budget.algorithm(SYMMETRY)) {
                symmetry = new CountSymmetry(original, lower, upper, budget);
            }
            return false;
        }
        complete = true;
        budget.note("count_order_encoding", "variables=" + lower.length + "->" + owner.length + "; trial=false; witness=" + (counts != null) + "; proven_infeasible=" + infeasible);
        return true;
    }

    private CountConflict decode(CountConflict conflict) {
        var assumptions = new ArrayList<ExactLinearProgram.Constraint>();
        for (var row : conflict.assumptions()) {
            budget.charge(1);
            if (row.terms().size() != 1) return null;
            var term = row.terms().entrySet().iterator().next();
            int literal = term.getKey(), id = owner[literal];
            boolean minimum = term.getValue().signum() < 0;
            if (!term.getValue().abs().equals(BigInteger.ONE) ||
                    !row.upper().equals(minimum ? BigInteger.ONE.negate() : BigInteger.ZERO)) return null;
            BigInteger bound = lower[id].add(BigInteger.valueOf(literal - start[id] + (minimum ? 1L : 0L)));
            assumptions.add(CountConflict.bound(id, bound, minimum));
        }
        return new CountConflict(assumptions);
    }

    public BigInteger[] counts() {
        return counts == null ? null : counts.clone();
    }

    @Override
    public boolean infeasible() {
        return infeasible;
    }

    @Override public List<CountConflict> learnedConflicts() {
        return learned.snapshot();
    }

    public long work() { return work; }
    public long progress() { return lazy != null ? lazy.progress() : search != null ? search.progress() : 0; }
    public boolean matches(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
        return original.equals(rows) && Arrays.equals(lower, low) && Arrays.equals(upper, high);
    }
    @Override
    public void close() {
        complete = true;
        releaseEncoding();
        if (symmetry != null) symmetry.close();
        if (lazy != null) lazy.close();
        symmetry = null;
        lazy = null;
        learned.close();
    }
}
