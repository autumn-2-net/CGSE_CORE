// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ZERO;
import static org.cgse.core.PlanningBudget.Operation.INTEGER;
import static org.cgse.core.PlanningBudget.Operation.SCAN;

/**
 * Optional root witness in the integer parameters of a ratio forest. A
 * source count is origin[i] + stride[i]*t[parameter[i]]. Fixed and omitted
 * coordinates are held at their proposed endpoint only for this search.
 * Failure here must never exclude a count, a branch or a physical schedule.
 */
final class CountParameterSearch implements CountContinuation {
    private final PlanningBudget.Meter service = new PlanningBudget.Meter();
    private enum Phase { COLUMNS, MAP, BANDS, INTERIOR, AFFINE, CHECK, DONE }

    private final List<ExactLinearProgram.Constraint> source;
    private final List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
    private final Map<Map<Integer, BigInteger>, BigInteger> faces = new HashMap<>();
    private final List<CountBandSearch.Band> bands = new ArrayList<>();
    private final CountRatioForest.Proposal origin;
    private CountRatioForest.Coordinates coordinates;
    private int[] parameter;
    private final BigInteger[] stride;
    private BigInteger[] low, high;
    private final PlanningBudget budget;
    private long memory;
    private final long workspace;
    private Phase phase = Phase.COLUMNS;
    private int cursor, columns, exact, checkedRows;
    private boolean endpoint = true;
    private CountBandSearch intervals;
    private CountInterior interior;
    private CountAffineLattice affine;
    private BigInteger[] hint, point;
    private CountRatioForest.Proposal result;

    static CountParameterSearch create(List<ExactLinearProgram.Constraint> source, long terms,
                                       CountRatioForest.Proposal origin, CountRatioForest.Coordinates coordinates,
                                       PlanningBudget budget) {
        // Keep the immutable inputs across handoff. The actual mapping,
        // projected terms and paired faces are admitted by the solver.
        long bytes = 1024L + 128L * (coordinates.group().length + (long) source.size() + terms);
        if (!budget.tryReserve(bytes)) return null;
        try {
            return new CountParameterSearch(source, terms, origin, coordinates, budget, bytes);
        } catch (RuntimeException | Error failure) {
            budget.release(bytes);
            throw failure;
        }
    }

    private CountParameterSearch(List<ExactLinearProgram.Constraint> source, long terms, CountRatioForest.Proposal origin,
                                 CountRatioForest.Coordinates coordinates, PlanningBudget budget, long bytes) {
        this.source = source;
        this.origin = origin;
        this.coordinates = coordinates;
        this.stride = coordinates.stride();
        this.budget = budget;
        this.memory = bytes;
        workspace = 1024L + 16L * stride.length + 64L * coordinates.free() + 320L * source.size() + 384L * terms;
    }

    CountRatioForest.Proposal result() { return result; }

    @Override public BigInteger[] counts() { return result == null ? null : result.counts(); }
    @Override public long work() { return service.work(); }

    // Parameters describe a restricted projection, never a transferable
    // exact search on the original rows.
    @Override public boolean matches(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
        return false;
    }

    @Override public boolean step() {
        try (var visit = service.enter(budget)) { return advance(); }
    }

    /** The parameter face omits coordinates. Recheck the caller's actual
     * rows before returning a vector, including any added while suspended. */
    boolean checkedStep(List<ExactLinearProgram.Constraint> constraints) {
        if (result == null) {
            if (!step()) return false;
            if (result == null) return true;
        }
        if (checkedRows < constraints.size()) {
            if (!CountBounds.holds(constraints.get(checkedRows), result.counts(), budget)) {
                result = null;
                return true;
            }
            if (++checkedRows < constraints.size()) return false;
        }
        budget.note("count_parameter_witness", "rows=" + checkedRows);
        return true;
    }

    private boolean advance() {
        budget.checkpoint();
        switch (phase) {
            case COLUMNS -> {
                if (parameter == null) {
                    if (!budget.tryReserve(workspace)) return true;
                    memory += workspace;
                    parameter = new int[stride.length];
                    low = new BigInteger[coordinates.free()];
                    high = new BigInteger[coordinates.free()];
                }
                // Roots precede their descendants. Zero denotes a fixed or
                // omitted variable, and positive columns are one-based.
                do {
                    budget.operation(SCAN, 0);
                    int v = coordinates.order()[cursor++], root = coordinates.group()[v];
                    if (v != root) parameter[v] = parameter[root];
                    else if (!coordinates.first()[v].equals(coordinates.last()[v])) {
                        var last = coordinates.last()[v];
                        low[columns] = ZERO;
                        high[columns] = last == null ? null : last.subtract(coordinates.first()[v]);
                        parameter[v] = ++columns;
                    }
                } while (cursor < coordinates.nodes() && !budget.yieldRequested());
                if (cursor < coordinates.nodes()) return false;
                coordinates = null;
                cursor = 0;
                phase = Phase.MAP;
            }
            case MAP -> {
                if (cursor < source.size()) {
                    budget.operation(SCAN, 0);
                    if (!project(source.get(cursor))) return true;
                    if (++cursor < source.size()) return false;
                }
                if (endpoint) {
                    result = origin;
                    return true;
                } else {
                    intervals = CountBandSearch.create(rows, bands, high, budget);
                    phase = Phase.BANDS;
                }
            }
            case BANDS -> {
                if (intervals != null) {
                    if (!intervals.step()) return false;
                    point = intervals.counts();
                    intervals.close();
                    intervals = null;
                    if (point != null) return restore();
                }
                if (exact == 0) {
                    interior = CountInterior.create(rows, low, high, budget, CountInterior.Margin.MATERIALS);
                } else if (exact < high.length && 2 * exact == rows.size()) {
                    interior = CountInterior.create(rows, low, high, budget, CountInterior.Margin.BOX);
                }
                phase = Phase.INTERIOR;
            }
            case INTERIOR -> {
                if (interior != null) {
                    if (!interior.step()) return false;
                    hint = interior.target();
                    interior.close();
                    interior = null;
                }
                if (hint == null) beginAffine();
                else {
                    point = hint;
                    phase = Phase.CHECK;
                    cursor = 0;
                }
            }
            case CHECK -> {
                if (cursor == rows.size()) return restore();
                if (!CountBounds.holds(rows.get(cursor), point, budget)) beginAffine();
                else if (++cursor == rows.size()) return restore();
            }
            case AFFINE -> {
                if (!affine.step()) return false;
                point = affine.counts();
                return point == null || restore();
            }
            case DONE -> { return true; }
        }
        return phase == Phase.DONE;
    }

    private boolean project(ExactLinearProgram.Constraint row) {
        var terms = new TreeMap<Integer, BigInteger>();
        var rhs = row.upper();
        for (var term : row.terms().entrySet()) {
            int v = term.getKey(), j = parameter[v] - 1;
            var a = term.getValue();
            budget.operations(INTEGER, Math.max(origin.counts()[v].bitLength(), a.bitLength()), 2);
            rhs = rhs.subtract(a.multiply(origin.counts()[v]));
            if (j >= 0) terms.merge(j, a.multiply(stride[v]), BigInteger::add);
        }
        var mapped = CountReduction.normalize(new ExactLinearProgram.Constraint(terms, rhs));
        if (mapped.terms().isEmpty()) return mapped.upper().signum() >= 0;
        rows.add(mapped);
        endpoint &= mapped.upper().signum() >= 0;
        var negated = new TreeMap<Integer, BigInteger>();
        for (var t : mapped.terms().entrySet()) {
            budget.operation(SCAN, 0);
            negated.put(t.getKey(), t.getValue().negate());
        }
        var reverse = faces.get(negated);
        if (reverse != null) {
            var lower = reverse.negate();
            if (lower.equals(mapped.upper())) exact++;
            bands.add(mapped.terms().values().iterator().next().signum() > 0
                    ? new CountBandSearch.Band(mapped.terms(), lower, mapped.upper())
                    : new CountBandSearch.Band(negated, mapped.upper().negate(), reverse));
        }
        faces.merge(mapped.terms(), mapped.upper(), BigInteger::min);
        return true;
    }

    private void beginAffine() {
        if (exact == 0) {
            phase = Phase.DONE;
            return;
        }
        affine = new CountAffineLattice(rows, low, high, budget);
        // Mixed equalities and inequalities generally have zero margin
        // in count space. Center the free coordinates after elimination.
        if (exact < high.length && (hint != null || 2 * exact < rows.size()))
            affine.interior(hint == null ? low : hint);
        phase = Phase.AFFINE;
    }

    private boolean restore() {
        var lifted = origin.counts().clone();
        for (int v = 0; v < parameter.length; v++) {
            budget.operation(SCAN, 0);
            int j = parameter[v] - 1;
            if (j < 0) continue;
            budget.operations(INTEGER, Math.max(stride[v].bitLength(), point[j].bitLength()), 2);
            lifted[v] = CountBounds.addProduct(lifted[v], stride[v], point[j]);
        }
        result = new CountRatioForest.Proposal(lifted, origin.independent());
        return true;
    }

    @Override public void close() {
        if (intervals != null) intervals.close();
        if (interior != null) interior.close();
        if (affine != null) affine.close();
        intervals = null;
        interior = null;
        affine = null;
        budget.release(memory);
        memory = 0;
    }
}
