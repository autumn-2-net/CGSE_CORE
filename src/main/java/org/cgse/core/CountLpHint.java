// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One bounded finite-domain relaxation supplies a preferred branch direction, never an integer fact. */
final class CountLpHint {

    /** The point remains owned until copied by a caller or this result is closed. */
    static final class Result implements AutoCloseable {

        final double[] point;
        private final PlanningBudget budget;
        private long memory;

        Result(double[] point, PlanningBudget budget, long memory) {
            this.point = point;
            this.budget = budget;
            this.memory = memory;
        }

        @Override
        public void close() {
            budget.release(memory);
            memory = 0;
        }
    }

    /** A frozen branch direction. Later branch bounds may change while this
     * LP progresses. Its coordinates only guide ordering in the new box. */
    static final class Session implements AutoCloseable {
        private CountNumericRelaxation.Projection numerical;
        private PlanningBudget budget;
        private Projection projection;
        private CountNumericRelaxation.Result ready;
        private long memory;

        boolean pending() { return projection != null; }

        Result start(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                     PlanningBudget budget) {
            if (pending()) throw new IllegalStateException("Hint already started");
            budget.checkpoint();
            if (low.length < 2 || high.length != low.length) return null;
            long terms = 0;
            for (var row : rows) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                terms += row.terms().size();
            }
            // This projection owns the immutable operands across scheduler turns.
            long base = 4096L + 256L * low.length + 384L * rows.size();
            if (terms > (Long.MAX_VALUE - base) / 320L) return null;
            long bytes = base + 320L * terms;
            if (!budget.tryReserveSpare(bytes)) return null;
            this.budget = budget;
            memory = bytes;
            try {
                projection = new CountLpHint(budget).project(rows, low, high);
                if (projection == null) { close(); return null; }
                numerical = new CountNumericRelaxation.Projection(budget, false);
                return budget.yieldRequested() ? null : resume();
            } catch (Stop stopped) {
                close();
                return null;
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        Result resume() {
            if (!pending()) throw new IllegalStateException("No pending hint");
            try {
                budget.checkpoint();
                if (ready == null) {
                    ready = numerical.solve(projection.rows, projection.cost, projection.entries);
                    if (ready == null) {
                        if (!numerical.pending()) close();
                        return null;
                    }
                    if (ready.point() == null) { close(); return null; }
                    if (budget.yieldRequested()) return null;
                }
                double[] point = new double[projection.low.length];
                for (int i = 0; i < point.length; i++) {
                    budget.check();
                    int id = projection.map[i];
                    point[i] = projection.low[i].doubleValue() + (id < 0 ? 0 : ready.point()[id]);
                }
                var result = new Result(point, budget, memory);
                memory = 0;
                close();
                return result;
            } catch (RuntimeException | Error failure) {
                close();
                throw failure;
            }
        }

        @Override public void close() {
            if (numerical != null) numerical.close();
            numerical = null;
            projection = null;
            ready = null;
            if (budget != null) budget.release(memory);
            memory = 0;
            budget = null;
        }
    }

    private record Projection(int[] map, BigInteger[] low, List<ExactLinearProgram.Constraint> rows,
                              BigInteger[] cost, long entries) {}

    private static final class Stop extends RuntimeException {
        Stop() { super(null, null, false, false); }
    }

    private final PlanningBudget budget;

    private CountLpHint(PlanningBudget budget) { this.budget = budget; }

    private Projection project(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
        int variables = low.length;
        int[] map = new int[variables];
        Arrays.fill(map, -1);
        List<Integer> free = new ArrayList<>();
        for (int i = 0; i < variables; i++) {
            check();
            if (low[i] == null || high[i] == null || low[i].signum() < 0 || high[i].bitLength() > 31 || low[i].compareTo(high[i]) > 0)
                return null;
            if (!low[i].equals(high[i])) {
                map[i] = free.size();
                free.add(i);
            }
        }
        if (free.isEmpty()) return null;
        // Each free column contributes one upper bound. Fixed columns and
        // implied rows take no place in the dense or sparse numerical model.
        long entries = free.size();
        List<ExactLinearProgram.Constraint> reduced = new ArrayList<>();
        int objective = -1;
        for (int r = 0; r < rows.size(); r++) {
            var row = rows.get(r);
            if (row.upper().bitLength() > 1024) return null;
            boolean positive = true;
            BigInteger bound = row.upper(), maximum = BigInteger.ZERO;
            // An unchanged column map can borrow the immutable original row.
            var terms = free.size() == variables ? null : new ExactLinearProgram.RowBuilder();
            {
                for (var term : row.terms().entrySet()) {
                    check();
                    int id = term.getKey();
                    var coefficient = term.getValue();
                    if (id < 0 || id >= variables || coefficient.bitLength() > 1024) return null;
                    positive &= coefficient.signum() > 0;
                    // Both endpoints are mathematical integers, including nonzero offsets.
                    if (low[id].signum() != 0) bound = subtract(bound, multiply(coefficient, low[id]));
                    if (map[id] >= 0) {
                        if (terms != null) terms.add(map[id], coefficient);
                        if (coefficient.signum() > 0) maximum = add(maximum, multiply(coefficient, high[id].subtract(low[id])));
                    }
                }
            }
            if (positive && row.terms().size() >= variables / 2 &&
                    (objective < 0 || row.terms().size() > rows.get(objective).terms().size()))
                objective = r;
            // A row implied by this finite box cannot improve this LP point.
            if (bound.compareTo(maximum) >= 0) continue;
            if (terms != null) reduced.add(terms.build(bound));
            else reduced.add(bound.equals(row.upper()) ? row : new ExactLinearProgram.Constraint(row.terms(), bound));
            entries += reduced.get(reduced.size() - 1).terms().size();
        }
        for (int i = 0; i < free.size(); i++) {
            check();
            int original = free.get(i);
            reduced.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), high[original].subtract(low[original])));
        }
        var cost = new BigInteger[free.size()];
        Arrays.fill(cost, BigInteger.ZERO);
        if (objective >= 0) for (var term : rows.get(objective).terms().entrySet()) {
            check();
            if (map[term.getKey()] >= 0) cost[map[term.getKey()]] = term.getValue().negate();
        }
        return new Projection(map, low.clone(), List.copyOf(reduced), cost, entries);
    }

    private BigInteger multiply(BigInteger a, BigInteger b) {
        if (a.bitLength() + b.bitLength() > 1024) throw new Stop();
        integer(Math.max(a.bitLength(), b.bitLength()));
        return a.multiply(b);
    }

    private BigInteger add(BigInteger a, BigInteger b) {
        integer(Math.max(a.bitLength(), b.bitLength()));
        return a.add(b);
    }

    private BigInteger subtract(BigInteger a, BigInteger b) {
        integer(Math.max(a.bitLength(), b.bitLength()));
        return a.subtract(b);
    }

    private void integer(int bits) {
        budget.operation(PlanningBudget.Operation.INTEGER, bits);
    }

    private void check() {
        budget.check();
    }
}
