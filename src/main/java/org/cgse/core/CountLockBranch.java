// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.BitSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;

/** Dynamic rounding locks. These preferences never restrict a domain.
 * Cold and incremental visits use the same maximum, votes and tie order. */
final class CountLockBranch implements AutoCloseable, PlanningBudget.Reclaimable {
    record Decision(int variable, boolean up) {}

    private static final class Scores {
        final int[] up, down;
        final double[] degree;

        Scores(int n) {
            up = new int[n];
            down = new int[n];
            degree = new double[n];
        }

        double score(int id, double activity) {
            return (up[id] + down[id]) * (1 + activity + degree[id]);
        }
    }

    /** Row identity includes the immutable upper bound. An inactive row
     * and a row with no free coordinate both contribute zero votes. */
    private static final class Snapshot {
        final BigInteger[] low, high;
        final double[] activity;
        final ExactLinearProgram.Constraint[] rows;
        final int[] votes;
        final BitSet dirtyRows, dirtyColumns;

        Snapshot(int n, int m) {
            low = new BigInteger[n];
            high = new BigInteger[n];
            activity = new double[n];
            rows = new ExactLinearProgram.Constraint[m];
            votes = new int[m];
            dirtyRows = new BitSet(m);
            dirtyColumns = new BitSet(n);
        }

        static long bytes(BigInteger value) {
            return value == null ? 0 : 32L + (value.bitLength() + 7L) / 8;
        }
    }

    private enum Phase { ROWS, BOUNDS, INVALIDATE, MAXIMUM, MARK, RESET, VOTE, SELECT }

    private final PlanningBudget budget;
    private Scores scores;
    private Snapshot saved;
    private long memory;
    private Decision decision;
    private boolean reuse, retain, needSelection;
    private Phase phase;

    private List<ExactLinearProgram.Constraint> rows;
    private CountColumns columns;
    private BigInteger[] low, high;
    private double[] activity;
    private Iterator<Map.Entry<Integer, BigInteger>> terms;
    private int row, variable, edge, free, best, fixed;
    private BigInteger maximum;

    CountLockBranch(PlanningBudget budget) { this.budget = budget; }

    boolean pending() { return phase != null; }
    Decision decision() { return decision; }
    int fixed() { return fixed; }

    void begin(List<ExactLinearProgram.Constraint> rows, CountColumns columns,
               BigInteger[] low, BigInteger[] high, double[] activity) {
        if (pending()) throw new IllegalStateException("Unfinished lock computation");
        this.rows = rows;
        this.columns = columns;
        this.low = low;
        this.high = high;
        this.activity = activity;
        row = variable = edge = fixed = 0;
        if (saved != null) budget.cacheScan();
        if (saved == null || low.length != saved.low.length || rows.size() != saved.rows.length) fresh();
        else {
            reuse = retain = true;
            needSelection = false;
            phase = Phase.ROWS;
        }
    }

    private void fresh() {
        release();
        reuse = false;
        needSelection = true;
        decision = null;
        row = 0;
        int n = low.length;
        long required = 256L + 24L * n;
        if (!budget.tryReserveSpare(required)) {
            finish();
            return;
        }
        memory = required;
        scores = new Scores(n);
        long extra = 512L + 32L * n + 16L * rows.size();
        // Each coordinate and row needs at least one stamp to be reusable.
        // Do not consume preparation or space on a known partial table.
        long stamps = ((long) n + rows.size()) * PlanningBudget.operationTicks(PlanningBudget.Operation.SCAN, 0);
        retain = budget.remainingCachePreparationTicks() >= stamps && budget.tryReserveSpare(extra);
        if (retain) {
            memory += extra;
            saved = new Snapshot(n, rows.size());
        }
        phase = Phase.BOUNDS;
        if (!retain) variable = n; // count fixed variables in selection instead
    }

    /** Keep only endpoints whose retention fits beside live searches.
     * Losing the write allowance never repeats a paid score computation. */
    private void compareBound(int id) {
        BigInteger lo = low[id], hi = high[id];
        if (lo.equals(hi)) fixed++;
        BigInteger prevLo = saved.low[id], prevHi = saved.high[id];
        boolean changed = !Objects.equals(lo, prevLo) || !Objects.equals(hi, prevHi);
        boolean repriced = activity[id] != saved.activity[id];
        if (reuse && changed) {
            if (lo.equals(hi) != prevLo.equals(prevHi)) saved.dirtyColumns.set(id);
            phase = Phase.INVALIDATE;
        }
        needSelection |= repriced;
        if (retain && (changed || repriced)) {
            long growth = Snapshot.bytes(lo) + Snapshot.bytes(hi) - Snapshot.bytes(prevLo) - Snapshot.bytes(prevHi);
            retain = budget.tryCacheScan(1) && (growth <= 0 || budget.tryReserveSpare(growth));
            if (!retain) return;
            if (growth < 0) budget.release(-growth);
            memory += growth;
            saved.low[id] = lo;
            saved.high[id] = hi;
            saved.activity[id] = activity[id];
        }
    }

    /** Resume only at a complete term or index entry. There is no local quota. */
    boolean step() {
        try {
            while (pending()) {
                switch (phase) {
                    case ROWS -> {
                        if (row == rows.size()) phase = Phase.BOUNDS;
                        else {
                            budget.cacheScan();
                            if (rows.get(row) != saved.rows[row]) fresh();
                            else row++;
                        }
                    }
                    case BOUNDS -> {
                        if (variable == low.length) nextRow(0);
                        else {
                            if (reuse || !retain) budget.cacheScan();
                            compareBound(variable++);
                        }
                    }
                    case INVALIDATE -> visitIncidence(variable - 1, Phase.BOUNDS);
                    case MAXIMUM -> {
                        if (terms.hasNext()) accumulate(terms.next());
                        else finishRow();
                    }
                    case MARK -> {
                        if (terms.hasNext()) {
                            budget.cacheScan();
                            saved.dirtyColumns.set(terms.next().getKey());
                        } else nextRow(row + 1);
                    }
                    case RESET -> resetColumn();
                    case VOTE -> {
                        if (terms.hasNext()) vote(terms.next());
                        else if (reuse) nextVoteRow(row + 1);
                        else nextRow(row + 1);
                    }
                    case SELECT -> {
                        if (variable < low.length) consider(variable++);
                        else {
                            decision = best < 0 ? null : new Decision(best, scores.down[best] >= scores.up[best]);
                            finish();
                        }
                    }
                }
                if (budget.yieldRequested()) break;
            }
            return !pending();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private void visitIncidence(int id, Phase after) {
        int r = columns.row(id, edge);
        if (r >= 0) {
            budget.cacheScan();
            saved.dirtyRows.set(r);
            edge++;
        } else {
            edge = 0;
            phase = after;
        }
    }

    private void nextRow(int from) {
        row = reuse ? saved.dirtyRows.nextSetBit(from) : from;
        if (row < 0 || row == rows.size()) {
            if (reuse) {
                variable = -1;
                phase = Phase.RESET;
            } else select();
            return;
        }
        if (reuse) saved.dirtyRows.clear(row);
        terms = rows.get(row).terms().entrySet().iterator();
        maximum = BigInteger.ZERO;
        free = 0;
        phase = Phase.MAXIMUM;
    }

    private void accumulate(Map.Entry<Integer, BigInteger> term) {
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        int id = term.getKey();
        BigInteger coefficient = term.getValue();
        if (coefficient.signum() != 0 && !low[id].equals(high[id])) free++;
        BigInteger endpoint = coefficient.signum() > 0 ? high[id] : low[id];
        if (endpoint == null) maximum = null;
        else if (maximum != null) {
            budget.operation(PlanningBudget.Operation.INTEGER, Math.max(coefficient.bitLength(), endpoint.bitLength()));
            maximum = maximum.add(coefficient.multiply(endpoint));
        }
    }

    private void finishRow() {
        var constraint = rows.get(row);
        if (constraint.terms().isEmpty()) budget.operation(PlanningBudget.Operation.SCAN, 0);
        boolean active = maximum == null || maximum.compareTo(constraint.upper()) > 0;
        int votes = active ? free : 0;
        if (saved != null && (!reuse || saved.votes[row] != votes)) {
            if (retain) retain = budget.tryCacheScan(1);
            saved.rows[row] = constraint;
            saved.votes[row] = votes;
            if (reuse) {
                terms = constraint.terms().entrySet().iterator();
                phase = Phase.MARK;
                return;
            }
        }
        if (!reuse && active) {
            terms = constraint.terms().entrySet().iterator();
            phase = Phase.VOTE;
        } else nextRow(row + 1);
    }

    /** Re-sum affected columns in original row order, even when cuts were
     * imported before indexing. Subtracting floating votes would drift. */
    private void resetColumn() {
        if (edge == 0) {
            variable = saved.dirtyColumns.nextSetBit(variable + 1);
            if (variable < 0) {
                nextVoteRow(0);
                return;
            }
            budget.cacheScan();
            needSelection = true;
            scores.up[variable] = scores.down[variable] = 0;
            scores.degree[variable] = 0;
            if (low[variable].equals(high[variable])) return;
        }
        visitIncidence(variable, Phase.RESET);
    }

    private void nextVoteRow(int from) {
        row = saved.dirtyRows.nextSetBit(from);
        if (row < 0) {
            saved.dirtyColumns.clear();
            select();
            return;
        }
        budget.cacheScan();
        saved.dirtyRows.clear(row);
        free = saved.votes[row];
        terms = free > 0 ? rows.get(row).terms().entrySet().iterator() : java.util.Collections.emptyIterator();
        phase = Phase.VOTE;
    }

    private void vote(Map.Entry<Integer, BigInteger> term) {
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        int id = term.getKey();
        if ((reuse && !saved.dirtyColumns.get(id)) || low[id].equals(high[id]) || term.getValue().signum() == 0) return;
        scores.degree[id] += 1.0 / free;
        if (term.getValue().signum() > 0) scores.up[id]++;
        else scores.down[id]++;
    }

    private void select() {
        if (!needSelection) finish();
        else {
            variable = 0;
            best = -1;
            phase = Phase.SELECT;
        }
    }

    private void consider(int id) {
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        if (low[id].equals(high[id])) {
            if (saved == null) fixed++;
        } else if (best < 0 || scores.score(id, activity[id]) > scores.score(best, activity[best])) best = id;
    }

    private void finish() {
        phase = null;
        rows = null;
        columns = null;
        low = high = null;
        maximum = null;
        activity = null;
        terms = null;
        if (!retain) release();
    }

    @Override public void trim(long request, PlanningBudget.Pressure level) {
        if (level == PlanningBudget.Pressure.CACHE && memory > 0 && budget.shortage(request) > 0) {
            if (pending()) retain = false;
            else release();
        }
    }

    private void release() {
        scores = null;
        saved = null;
        if (memory != 0) budget.release(memory);
        memory = 0;
    }

    @Override public void close() {
        retain = false;
        finish();
    }
}
