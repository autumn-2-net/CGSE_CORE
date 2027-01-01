// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CountLpProjection.finite;
import static org.cgse.core.CountLpProjection.bounded;

/** Bounded integer LP proposals on complete sparse row supports, never a numerical proof. */
final class CountIntegerLpLearning implements AutoCloseable {

    private final CountLpLearning.Session numerical = new CountLpLearning.Session(true);
    private PlanningBudget budget;
    private List<ExactLinearProgram.Constraint> sources = List.of(), projected = List.of();
    private int[] columns = new int[0], rowIds = new int[0];
    private BitSet blocked;
    private int variables;
    private long memory, builds, hits;

    /** The numerical kernel needs a complete bounded row, not finite
     * bounds on unrelated variables. Return the row we actually inspected;
     * a missed or interrupted scan has no proof meaning. */
    static int support(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                       PlanningBudget budget) {
        if (low.length != high.length || low.length < 2) return -1;
        var scan = new RowScan();
        for (int r = 0; r < rows.size(); r++) {
            budget.charge(1);
            var row = rows.get(r);
            if (row.terms().size() > 1 && scan.advance(row, low, high, budget, null) && scan.kind == Support.INTEGER)
                return r;
        }
        return -1;
    }

    private enum Support { NONE, BOUNDED, WEIGHTED, INTEGER }

    /** Do not union a single column until the entire row is bounded. */
    private static final class RowScan {
        private Iterator<Map.Entry<Integer, BigInteger>> entries;
        private boolean integer, weighted;
        private Support kind;

        boolean advance(ExactLinearProgram.Constraint row, BigInteger[] low, BigInteger[] high,
                        PlanningBudget budget, BitSet blocked) {
            if (entries == null) {
                kind = Support.NONE;
                if (row.terms().isEmpty() || !finite(row.upper())) return true;
                integer = weighted = false;
                entries = row.terms().entrySet().iterator();
            }
            boolean first = true;
            while (entries.hasNext()) {
                if (!first && blocked != null && budget.workerYieldRequested()) return false;
                first = false;
                budget.charge(1);
                var term = entries.next();
                int id = term.getKey();
                if (id < 0 || id >= low.length || !finite(term.getValue())) {
                    entries = null;
                    return true;
                }
                if (!bounded(low[id], high[id])) {
                    if (blocked != null) blocked.set(id);
                    entries = null;
                    return true;
                }
                if (!low[id].equals(high[id])) {
                    integer |= !IntegerBounds.binary(low[id], high[id]);
                    weighted |= term.getValue().abs().compareTo(BigInteger.ONE) > 0;
                }
            }
            entries = null;
            kind = !weighted ? Support.BOUNDED : integer ? Support.INTEGER : Support.WEIGHTED;
            return true;
        }
    }

    private Preparation preparation;
    // Projected box references belong to the paid support. They identify the
    // domain of a partially restored proposal if solve() is called again.
    private BigInteger[] activeLow, activeHigh;
    private Restore restoring;

    CountLpLearning.Result solve(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                                 int focus, PlanningBudget budget) {
        if (this.budget != budget) {
            close();
            this.budget = budget;
        }
        if (low.length != high.length) { clearKernel(); return null; }
        try {
            if (preparation != null) {
                if (preparation.focus == focus && CountLpMatch.sources(preparation.rows, rows, budget)
                        && Arrays.equals(preparation.low, low) && Arrays.equals(preparation.high, high))
                    return advancePreparation();
                clearKernel();
            }
            long bytes = 512L + 16L * low.length + 8L * rows.size();
            if (!budget.tryReserveAfterCache(bytes)) {
                clearKernel();
                if (!budget.tryReserveAfterCache(bytes)) return null;
            }
            try {
                preparation = new Preparation(rows, low, high, focus, bytes);
            } catch (RuntimeException | Error failure) {
                budget.release(bytes);
                throw failure;
            }
            return advancePreparation();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    boolean pending() { return preparation != null || restoring != null || numerical.pending(); }

    /** This continuation owns both the projection and its inverse. */
    CountLpLearning.Result resume() {
        try {
            if (preparation != null) return advancePreparation();
            return restoring == null ? lift(numerical.resume()) : restoring.advance();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private CountLpLearning.Result lift(CountLpLearning.Result result) {
        if (result == null) return null;
        long bytes = 256L + 16L * variables + 192L * columns.length + (result.cut == null ? 0 :
                512L * result.cut.row().terms().size() + 256L * result.cut.parents().size());
        boolean reserved = false;
        try {
            if (!(reserved = budget.tryReserveAfterCache(bytes))) return null;
            restoring = new Restore(result, bytes);
        } finally {
            if (restoring == null) {
                result.close();
                if (reserved) budget.release(bytes);
            }
        }
        return restoring.advance();
    }

    /** Keep the proposal and the inverse map together across worker visits. */
    private final class Restore implements AutoCloseable {
        final CountLpLearning.Result result;
        final double[] point;
        final BigInteger[] integerPoint;
        final Map<Integer, BigInteger> terms, parents;
        final Iterator<Map.Entry<Integer, BigInteger>> coefficients, weights;
        long bytes;
        int index;

        Restore(CountLpLearning.Result result, long bytes) {
            this.result = result;
            this.bytes = bytes;
            integerPoint = result.integerPoint == null ? null : new BigInteger[variables];
            point = result.point == null ? null : new double[variables];
            // Unrepresented columns have no LP suggestion. They are not zero.
            if (point != null) Arrays.fill(point, Double.NaN);
            terms = result.cut == null ? null : new TreeMap<>();
            parents = result.cut == null ? null : new TreeMap<>();
            coefficients = terms == null ? null : result.cut.row().terms().entrySet().iterator();
            weights = parents == null ? null : result.cut.parents().entrySet().iterator();
        }

        CountLpLearning.Result advance() {
            while (point != null && index < columns.length) {
                budget.charge(1);
                point[columns[index]] = result.point[index];
                if (integerPoint != null) integerPoint[columns[index]] = result.integerPoint[index];
                index++;
                if (budget.workerYieldRequested()) return null;
            }
            CountLpLearning.Cut cut = null;
            if (result.cut != null) {
                while (coefficients.hasNext()) {
                    budget.charge(1);
                    var term = coefficients.next();
                    terms.put(columns[term.getKey()], term.getValue());
                    if (budget.workerYieldRequested()) return null;
                }
                while (weights.hasNext()) {
                    budget.charge(1);
                    var parent = weights.next();
                    parents.put(rowIds[parent.getKey()], parent.getValue());
                    if (budget.workerYieldRequested()) return null;
                }
                cut = new CountLpLearning.Cut(new ExactLinearProgram.Constraint(terms, result.cut.row().upper()),
                        parents, result.cut.divisor());
            }
            var lifted = new CountLpLearning.Result(point, cut, result.numericalInfeasible, result.numericalWork,
                    budget, bytes, integerPoint);
            bytes = 0;
            close();
            return lifted;
        }

        @Override public void close() {
            restoring = null;
            result.close();
            budget.release(bytes);
        }
    }

    private CountLpLearning.Result advancePreparation() {
        var cursor = preparation;
        budget.checkpoint();
        if (!cursor.step()) return null;
        preparation = null;
        budget.release(cursor.scratch);
        if (cursor.lower == null) return null;
        if (restoring != null) {
            if (Arrays.equals(activeLow, cursor.lower) && Arrays.equals(activeHigh, cursor.upper))
                return restoring.advance();
            restoring.close();
        }
        activeLow = cursor.lower;
        activeHigh = cursor.upper;
        return lift(numerical.solve(projected, activeLow, activeHigh, budget));
    }

    private enum Pass { CACHE, BLOCKED, FOCUS, COLUMNS, BUILD, SCAN, UNION, FILTER, REMAP, BOUNDS }

    /** Retain the full finite component, including rows discovered late.
     * Cache comparisons use only cache service. A miss owns one construction
     * cursor until the row order and the inverse map have both been frozen. */
    private final class Preparation {
        final List<ExactLinearProgram.Constraint> rows;
        final BigInteger[] low, high;
        final int focus;
        final RowScan scan = new RowScan();
        long scratch, terms;
        Pass pass;
        int row, anchor = -1, root, width, count, next, mapped;
        int[] parent, first;
        BitSet missing;
        Iterator<Integer> ids;
        Iterator<Map.Entry<Integer, BigInteger>> entries;
        List<ExactLinearProgram.Constraint> reduced;
        ExactLinearProgram.RowBuilder remapped;
        BigInteger[] lower, upper;

        Preparation(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                    int focus, long scratch) {
            this.rows = List.copyOf(rows);
            this.low = low.clone();
            this.high = high.clone();
            this.focus = focus;
            this.scratch = scratch;
            pass = projected.isEmpty() || variables != low.length || sources.size() != rows.size()
                    ? Pass.BUILD : Pass.CACHE;
        }

        private void bounds() {
            lower = new BigInteger[columns.length];
            upper = new BigInteger[columns.length];
            row = 0;
            pass = Pass.BOUNDS;
        }

        boolean step() {
            long start = budget.serviceTicks();
            while (budget.serviceTicks() == start || !budget.workerYieldRequested()) switch (pass) {
                case CACHE -> {
                    if (sources == rows || row == rows.size()) {
                        row = blocked.nextSetBit(0);
                        pass = Pass.BLOCKED;
                    } else {
                        budget.cacheScan();
                        if (sources.get(row) != rows.get(row)) pass = Pass.BUILD;
                        row++;
                    }
                }
                case BLOCKED -> {
                    if (row < 0) {
                        row = 0;
                        pass = focus < 0 || focus >= rows.size() ? Pass.COLUMNS : Pass.FOCUS;
                    } else {
                        budget.cacheScan();
                        if (bounded(low[row], high[row])) pass = Pass.BUILD;
                        else row = blocked.nextSetBit(row + 1);
                    }
                }
                case FOCUS -> {
                    if (row == rowIds.length) pass = Pass.BUILD;
                    else {
                        budget.cacheScan();
                        if (rowIds[row++] == focus) { row = 0; pass = Pass.COLUMNS; }
                    }
                }
                case COLUMNS -> {
                    if (row == columns.length) { hits++; bounds(); }
                    else {
                        budget.cacheScan();
                        int id = columns[row++];
                        if (!bounded(low[id], high[id])) pass = Pass.BUILD;
                    }
                }
                case BUILD -> {
                    discardProjection();
                    long bytes = 4096L + 4L * low.length + 4L * rows.size() + (low.length + 7L) / 8;
                    if (!budget.tryReserveAfterCache(bytes)) return true;
                    scratch += bytes;
                    parent = new int[low.length];
                    first = new int[rows.size()];
                    Arrays.fill(parent, -1);
                    Arrays.fill(first, -1);
                    missing = new BitSet(low.length);
                    row = 0;
                    pass = Pass.SCAN;
                }
                case SCAN -> {
                    if (row == rows.size()) {
                        if (anchor < 0) return true;
                        root = find(parent, first[anchor]);
                        width = -parent[root];
                        if (width < 2) return true;
                        row = 0;
                        pass = Pass.FILTER;
                        continue;
                    }
                    if (scan.entries == null) budget.charge(1);
                    var source = rows.get(row);
                    if (!scan.advance(source, low, high, budget, missing)) return false;
                    if (scan.kind == Support.NONE) { row++; continue; }
                    if (source.terms().size() > 1 && (row == focus || anchor < 0 && scan.kind != Support.BOUNDED))
                        anchor = row;
                    ids = source.terms().keySet().iterator();
                    pass = Pass.UNION;
                }
                case UNION -> {
                    if (!ids.hasNext()) { row++; pass = Pass.SCAN; continue; }
                    budget.charge(1);
                    int id = ids.next();
                    if (first[row] < 0) first[row] = id;
                    else connect(parent, first[row], id);
                }
                case FILTER -> {
                    if (row < rows.size()) {
                        budget.charge(1);
                        if (first[row] >= 0 && find(parent, first[row]) == root) {
                            count++;
                            terms += rows.get(row).terms().size();
                        } else first[row] = -1;
                        row++;
                        continue;
                    }
                    long base = 4096L + 256L * width + 192L * count + 16L * rows.size() + (low.length + 7L) / 8;
                    if (terms > (Long.MAX_VALUE - base) / 256L || !budget.tryReserveAfterCache(base + 256L * terms))
                        return true;
                    memory = base + 256L * terms;
                    variables = low.length;
                    columns = new int[width];
                    rowIds = new int[count];
                    // Membership is frozen. Reuse parent as the inverse map.
                    Arrays.fill(parent, -1);
                    reduced = new ArrayList<>(count);
                    row = anchor;
                    pass = Pass.REMAP;
                }
                case REMAP -> {
                    if (entries == null) {
                        if (next == count) {
                            blocked = missing;
                            sources = rows;
                            projected = List.copyOf(reduced);
                            builds++;
                            budget.note("count_integer_lp_support", "variables=" + columns.length + "/" + low.length +
                                    "; rows=" + rowIds.length + "/" + rows.size() + "; complete_row_support");
                            bounds();
                            continue;
                        }
                        budget.charge(1);
                        if (first[row] >= 0) {
                            rowIds[next++] = row;
                            remapped = new ExactLinearProgram.RowBuilder();
                            entries = rows.get(row).terms().entrySet().iterator();
                            continue;
                        }
                    } else if (entries.hasNext()) {
                        budget.charge(1);
                        var term = entries.next();
                        int id = term.getKey();
                        if (parent[id] < 0) {
                            columns[mapped] = id;
                            parent[id] = mapped++;
                        }
                        remapped.add(parent[id], term.getValue());
                        continue;
                    } else {
                        reduced.add(remapped.build(rows.get(row).upper()));
                        entries = null;
                    }
                    row = row + 1 == rows.size() ? 0 : row + 1;
                }
                case BOUNDS -> {
                    if (row == columns.length) return true;
                    budget.charge(1);
                    lower[row] = low[columns[row]];
                    upper[row] = high[columns[row]];
                    row++;
                }
            }
            return false;
        }
    }

    private static int find(int[] parent, int id) {
        while (parent[id] >= 0) {
            int next = parent[id];
            if (parent[next] >= 0) parent[id] = parent[next];
            id = next;
        }
        return id;
    }

    private static void connect(int[] parent, int i, int j) {
        int a = find(parent, i), b = find(parent, j);
        if (a == b) return;
        if (parent[a] > parent[b]) {
            int tmp = a;
            a = b;
            b = tmp;
        }
        parent[a] += parent[b];
        parent[b] = a;
    }

    private void clearKernel() {
        if (preparation != null) {
            budget.release(preparation.scratch);
            preparation = null;
        }
        discardProjection();
    }

    private void discardProjection() {
        // A partial numeric tableau belongs to this exact lifted support.
        // Failed preparation of a replacement must not leave a stale pending
        // flag that prevents the LCG owner from continuing its search.
        if (restoring != null) restoring.close();
        activeLow = activeHigh = null;
        if (numerical.pending()) numerical.close();
        if (budget != null) budget.release(memory);
        memory = 0;
        sources = projected = List.of();
        blocked = null;
        columns = rowIds = new int[0];
    }

    @Override public void close() {
        numerical.close();
        clearKernel();
        if (budget != null && builds > 0) budget.note("count_integer_lp_support", "builds=" + builds + "; reused=" + hits);
        budget = null;
    }
}
