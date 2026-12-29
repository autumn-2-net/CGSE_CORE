// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Bounded numerical relaxation used only to suggest integer witnesses and row
 * combinations. A floating point status, objective or multiplier is never a
 * feasibility proof: callers must validate every conclusion with exact integers.
 */
final class CountNumericRelaxation {

    record Result(double[] point, double[] dual, boolean phaseOneInfeasible, long work, int pivots) {}

    /** One order owns a bounded pair of bases; every reuse checks its matrix and objective. */
    static final class Session implements AutoCloseable {

        private record Saved(CountNumericRelaxation solver, List<ExactLinearProgram.Constraint> matrix,
                             BigInteger[] objective, long memory) {}

        private PlanningBudget budget;
        private CountNumericRelaxation solver;
        private List<ExactLinearProgram.Constraint> matrix;
        private BigInteger[] objective;
        private Saved previous;
        private long memory, reused, rebuilt, invalidated, fallbacks, restored;
        private final boolean retainCold, wideProjection;
        private boolean coldPending, warmPending;
        private long resumed, warmResumed;

        Session() { this(false); }

        /** Explicit opt-in: retain primal and dual progress at safe continuation boundaries. */
        Session(boolean retainCold) { this(retainCold, false); }

        /** A separate projected candidate may use a wider, still bounded tableau. */
        Session(boolean retainCold, boolean wideProjection) {
            this.retainCold = retainCold;
            this.wideProjection = wideProjection;
        }

        Result solve(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] costs,
                     PlanningBudget budget) {
            return solve(variables, rows, costs, budget, null);
        }

        Result solve(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] costs,
                     PlanningBudget budget, int[] oldToNew) {
            if (this.budget != budget) {
                clear();
                this.budget = budget;
            }
            long started = budget.threadTicks();
            try {
                budget.checkpoint();
                if (!admissible(variables, rows, costs, wideProjection)) {
                    clear();
                    return null;
                }
                boolean matching = solver != null && matches(solver, matrix, objective, variables, rows, costs, pending());
                if (pending()) {
                    // A partial primal OR dual tableau belongs to one exact
                    // RHS. It is not a completed basis for a different branch.
                    if (matching) {
                        boolean wasWarm = warmPending;
                        Result result = null;
                        try {
                            if (warmPending) {
                                warmResumed++;
                                result = solver.warmRetained(rows);
                                if (result != null) reused++;
                            } else {
                                resumed++;
                                result = solver.solveRetained();
                            }
                            coldPending = warmPending = false;
                        } catch (Pause ignored) {
                            // Every mutation and basis swap of this pivot committed.
                        } catch (Stop ignored) {
                            coldPending = warmPending = false;
                        } finally { solver.flush(); }
                        if (pending() || result != null || !wasWarm) {
                            if (!pending() && (result == null || result.phaseOneInfeasible())) clearActive();
                            return result == null ? null : accounted(result, started);
                        }
                        // Numerical trouble or an unproductive dual run may
                        // still try a cold solve with this visit's remainder.
                        fallbacks++;
                    } else invalidated++;
                    clearActive();
                    matching = false;
                }
                if (!matching && previous != null && matches(previous.solver(), previous.matrix(), previous.objective(),
                        variables, rows, costs, false)) {
                    var saved = previous;
                    previous = solver == null ? null : new Saved(solver, matrix, objective, memory);
                    solver = saved.solver();
                    matrix = saved.matrix();
                    objective = saved.objective();
                    memory = saved.memory();
                    matching = true;
                    restored++;
                }
                boolean growing = false;
                if (solver != null) {
                    if (matching) {
                        Result result = null;
                        try {
                            solver.beginWarm();
                            if (retainCold) {
                                matrix = List.copyOf(rows);
                                warmPending = true;
                                result = solver.warmRetained(rows);
                                warmPending = false;
                            } else result = solver.warm(rows);
                        } catch (Pause ignored) {
                            // Keep the RHS transformation and complete dual
                            // pivots under the same request's existing budget.
                        } catch (Stop ignored) {
                            warmPending = false;
                        } finally {
                            solver.flush();
                        }
                        if (warmPending) return null;
                        if (result != null) {
                            reused++;
                            return accounted(result, started);
                        }
                        fallbacks++;
                        // An interrupted warm tableau is not a reusable basis.
                        clearActive();
                    } else {
                        growing = oldToNew != null && retainCold && solver.coldPhase == 3 &&
                                (solver.warmPhase == 0 || solver.warmPhase == 6) && variables > solver.variables &&
                                oldToNew.length == solver.variables && rows.size() == solver.rowCount;
                        if (!growing) invalidated++;
                        // A monotone projection never returns to the old size.
                        if (oldToNew != null && !growing) clear();
                        else park();
                    }
                }
                long terms = 0;
                for (var row : rows) terms += row.terms().size();
                // The snapshot can outlive the caller's projected rows. Include
                // their maps and finite-double (at most 1024-bit) integer data,
                // plus the separately retained objective, before copying them.
                long workspace = workspaceBytes(variables, rows.size());
                long bytes = retainedBytes(variables, rows.size(), terms);
                // A lift reads the caller's projection. Retain the new snapshot
                // only after the previous snapshot and tableau are unlinked.
                long extra = growing && previous != null ? Math.max(workspace, bytes - previous.memory()) : bytes;
                boolean reserved = budget.tryReserve(extra);
                if (!reserved && previous != null) {
                    clearPrevious();
                    extra = bytes;
                    reserved = budget.tryReserve(bytes);
                }
                if (!reserved) {
                    // Retaining a matrix is optional; its smaller cold workspace
                    // can still fit under the same request's memory limit.
                    var result = CountNumericRelaxation.solve(variables, rows, costs, budget, wideProjection);
                    return result == null ? null : accounted(result, started);
                }
                memory = extra;
                solver = new CountNumericRelaxation(variables, rows.size(), budget);
                boolean expanded = false;
                if (growing && previous != null) {
                    boolean rejected = false;
                    try {
                        expanded = solver.extend(previous, rows, costs, oldToNew, terms);
                        if (expanded) reused++;
                        else fallbacks++;
                    } catch (Stop incompatible) {
                        fallbacks++;
                        rejected = true;
                    } finally {
                        long surplus = memory + previous.memory() - bytes;
                        previous = null;
                        memory = bytes;
                        budget.release(surplus);
                        solver.flush();
                    }
                    if (rejected) {
                        solver = null;
                        solver = new CountNumericRelaxation(variables, rows.size(), budget);
                    }
                }
                Result result;
                try {
                    if (!expanded) solver.initialize(rows, costs, wideProjection);
                    if (retainCold) {
                        matrix = List.copyOf(rows);
                        objective = costs.clone();
                        coldPending = true;
                    }
                    result = retainCold ? solver.solveRetained() : solver.solve();
                    coldPending = false;
                } catch (Pause ignored) {
                    result = null;
                } catch (Stop ignored) {
                    coldPending = false;
                    result = null;
                } finally {
                    solver.flush();
                }
                if (!expanded) rebuilt++;
                if (result != null && !result.phaseOneInfeasible()) {
                    matrix = List.copyOf(rows);
                    objective = costs.clone();
                } else if (!coldPending) clearActive();
                return result == null ? null : accounted(result, started);
            } catch (RuntimeException | Error failure) {
                clear();
                throw failure;
            }
        }

        boolean pending() { return coldPending || warmPending; }
        long resumed() { return resumed; }
        long warmResumed() { return warmResumed; }

        private boolean matches(CountNumericRelaxation solver, List<ExactLinearProgram.Constraint> matrix, BigInteger[] objective,
                                int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] costs,
                                boolean sameBounds) {
            if (solver.variables != variables || matrix.size() != rows.size() || !Arrays.equals(objective, costs)) return false;
            // matrix is an immutable List.copyOf snapshot of immutable rows.
            // An owned prepared projection can hand that very list back; no
            // repeated row scan is needed to prove an unchanged pending scope.
            if (sameBounds && matrix == rows) return true;
            for (int r = 0; r < rows.size(); r++) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (sameBounds && !matrix.get(r).upper().equals(rows.get(r).upper())) return false;
                var old = matrix.get(r).terms();
                var next = rows.get(r).terms();
                if (old == next) continue;
                if (old.size() != next.size()) return false;
                for (var term : old.entrySet()) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    if (!term.getValue().equals(next.get(term.getKey()))) return false;
                }
            }
            return true;
        }

        private Result accounted(Result result, long started) {
            return new Result(result.point(), result.dual(), result.phaseOneInfeasible(),
                    budget.workSince(started), result.pivots());
        }

        long reused() {
            return reused;
        }

        long rebuilt() {
            return rebuilt;
        }

        long invalidated() {
            return invalidated;
        }

        long fallbacks() {
            return fallbacks;
        }

        long restored() {
            return restored;
        }

        private void park() {
            clearPrevious();
            // Keeping an inactive basis is optional and must leave room for
            // other arms. No new budget or unaccounted copy is created here.
            if (matrix != null) {
                previous = new Saved(solver, matrix, objective, memory);
                solver = null;
                matrix = null;
                objective = null;
                memory = 0;
            } else clearActive();
        }

        private void clearPrevious() {
            if (previous != null) budget.release(previous.memory());
            previous = null;
        }

        private void clear() {
            clearActive();
            clearPrevious();
        }

        private void clearActive() {
            coldPending = warmPending = false;
            solver = null;
            matrix = null;
            objective = null;
            if (budget != null) budget.release(memory);
            memory = 0;
        }

        @Override
        public void close() {
            clear();
        }
    }

    /**
     * One immutable projection. Its owner keeps the exact operands live
     * through the last visit, so no second RHS snapshot is needed here.
     * Visits yield at complete pivots, but exhaustion of the enclosing
     * search share discards an interrupted tableau at the scalar boundary.
     */
    static final class Projection implements AutoCloseable {
        private final PlanningBudget budget;
        private final boolean wide;
        private CountSparseRelaxation sparse;
        private CountNumericRelaxation dense;
        private long memory;
        private boolean pending;

        Projection(PlanningBudget budget, boolean wide) {
            this.budget = budget;
            this.wide = wide;
        }

        boolean pending() { return pending; }

        Result solve(List<ExactLinearProgram.Constraint> rows, BigInteger[] costs, long entries) {
            budget.checkpoint();
            int n = costs.length, m = rows.size();
            boolean legacy = denseShape(n, m, wide);
            if (!pending && (!legacy || CountSparseRelaxation.economical(n, m, entries)))
                sparse = new CountSparseRelaxation(true);
            pending = false;
            if (sparse != null) {
                var proposal = sparse.solve(n, rows, costs, budget);
                pending = sparse.pending();
                if (pending || proposal != null) return proposal;
                // Only an early refusal may switch representation, with
                // the remaining share on the next visit.
                sparse.close();
                sparse = null;
                pending = legacy;
                return null;
            }
            if (!legacy) return null;
            return solveDense(rows, costs);
        }

        Result solveDense(List<ExactLinearProgram.Constraint> rows, BigInteger[] costs) {
            budget.checkpoint();
            pending = false;
            int n = costs.length, m = rows.size();
            if (!denseShape(n, m, wide)) return null;
            boolean first = dense == null;
            if (first) {
                long bytes = workspaceBytes(n, m);
                if (!budget.tryReserve(bytes)) return null;
                memory = bytes;
                dense = new CountNumericRelaxation(n, m, budget);
            }
            try {
                if (first) dense.initialize(rows, costs, wide);
                if (first && budget.yieldRequested()) {
                    pending = true;
                    return null;
                }
                return dense.solveRetained();
            } catch (Pause yield) {
                pending = true;
                return null;
            } catch (Stop declined) {
                return null;
            } finally {
                dense.flush();
            }
        }

        // A numerical basis is an ordering hint for exact reconstruction.
        int[] basis() {
            if (dense == null || pending) return null;
            var basis = dense.basic;
            var seen = new BitSet(dense.variables + basis.length);
            for (int id : basis) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (id < 0 || id >= dense.variables + basis.length || seen.get(id)) return null;
                seen.set(id);
            }
            return basis.clone();
        }

        @Override public void close() {
            if (sparse != null) sparse.close();
            sparse = null;
            dense = null;
            pending = false;
            budget.release(memory);
            memory = 0;
        }
    }

    private static final double EPSILON = 1e-8;
    private static final int OPERATIONS_PER_UNIT = 16;

    private static final class Stop extends RuntimeException {

        Stop() {
            super(null, null, false, false);
        }
    }

    private static final class Pause extends RuntimeException {
        Pause() { super(null, null, false, false); }
    }

    private final int variables, rowCount;
    private final double[][] tableau;
    private final int[] basic, nonbasic, pivotColumns;
    private final double[] rowScales, rightHandSides, transformedBounds;
    private final PlanningBudget budget;
    private double objectiveScale;
    private long operations, charged;
    private int pivots;
    private int coldPhase, coldRow, coldIterations;
    private int warmPhase, warmRow, warmColumn, warmIterations;
    private double warmObjective;
    private Result warmResult;
    private boolean retainedCold;

    static Result solve(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] objective,
                        PlanningBudget budget) {
        return solve(variables, rows, objective, budget, false);
    }

    private static Result solve(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] objective,
                                PlanningBudget budget, boolean wideProjection) {
        if (!admissible(variables, rows, objective, wideProjection)) return null;
        long bytes = workspaceBytes(variables, rows.size());
        if (!budget.tryReserve(bytes)) return null;
        CountNumericRelaxation solver = null;
        try {
            solver = new CountNumericRelaxation(variables, rows.size(), budget);
            // Initialize only after assigning solver so a rejected conversion
            // still charges its last partial batch and releases its workspace.
            solver.initialize(rows, objective, wideProjection);
            return solver.solve();
        } catch (Stop stopped) {
            return null;
        } finally {
            try {
                if (solver != null) solver.flush();
            } finally {
                budget.release(bytes);
            }
        }
    }

    private static boolean admissible(int variables, List<ExactLinearProgram.Constraint> rows,
                                      BigInteger[] objective, boolean wideProjection) {
        return denseShape(variables, rows.size(), wideProjection) && objective.length == variables;
    }

    static int denseColumns(boolean wide) {
        return wide ? 1024 : 512;
    }

    static boolean denseShape(int variables, int rows, boolean wide) {
        return variables >= 1 && variables <= denseColumns(wide) && rows <= 2048 &&
                (rows + 2L) * (variables + 2L) <= (wide ? 2_097_152 : 1_048_576);
    }

    static long workspaceBytes(int variables, int rows) {
        return 4096L + (rows + 2L) * (variables + 2L) * Double.BYTES + 96L * (variables + rows);
    }

    static long retainedBytes(int variables, int rows, long terms) {
        return workspaceBytes(variables, rows) + 256L * (rows + variables + terms);
    }

    private CountNumericRelaxation(int variables, int rowCount, PlanningBudget budget) {
        this.variables = variables;
        this.rowCount = rowCount;
        this.budget = budget;
        tableau = new double[rowCount + 2][variables + 2];
        basic = new int[rowCount];
        nonbasic = new int[variables + 1];
        pivotColumns = new int[variables + 2];
        rowScales = new double[rowCount];
        rightHandSides = new double[rowCount];
        transformedBounds = new double[rowCount];
    }

    private long warmVisitStart;

    private void beginWarm() {
        // A new RHS starts a new solve. Handoffs within the same solve carry
        // the partly billed scalar batch so it cannot be rounded up twice.
        operations = charged = 0;
        pivots = 0;
        warmPhase = warmRow = warmColumn = warmIterations = 0;
        warmObjective = 0;
        warmResult = null;
    }

    private Result warmRetained(List<ExactLinearProgram.Constraint> rows) {
        retainedCold = true;
        warmVisitStart = operations;
        try { return warm(rows); }
        finally {
            retainedCold = false;
        }
    }

    private void warmOperation() {
        // These updates have durable scalar cursors. A new visit always
        // completes at least one block before consulting the outer turn.
        if (retainedCold && operations > warmVisitStart && (operations & 255) == 0 && budget.yieldRequested()) throw new Pause();
        operation();
    }

    /** Recompute B^-1*b, then dual-simplex. Every cursor commits after its scalar update. */
    private Result warm(List<ExactLinearProgram.Constraint> rows) {
        if (warmPhase == 0) {
            while (warmColumn <= variables) {
                warmOperation();
                if (nonbasic[warmColumn] != -1 && tableau[rowCount][warmColumn] < -EPSILON) throw new Stop();
                warmColumn++;
            }
            warmPhase = 1;
        }
        if (warmPhase == 1) {
            while (warmRow < rowCount) {
                warmOperation();
                if (basic[warmRow] < 0) throw new Stop();
                rightHandSides[warmRow] = finite(rows.get(warmRow).upper().doubleValue() / rowScales[warmRow]);
                warmRow++;
            }
            warmRow = 0;
            warmPhase = 2;
        }
        if (warmPhase == 2) {
            while (warmRow < rowCount) {
                warmOperation();
                transformedBounds[warmRow] = basic[warmRow] >= variables ? rightHandSides[basic[warmRow] - variables] : 0;
                warmRow++;
            }
            warmColumn = 0;
            warmRow = -1;
            warmPhase = 3;
        }
        if (warmPhase == 3) {
            while (warmColumn <= variables) {
                if (nonbasic[warmColumn] >= variables) {
                    double value = rightHandSides[nonbasic[warmColumn] - variables];
                    if (warmRow < 0) {
                        warmOperation();
                        warmObjective = finite(warmObjective + tableau[rowCount][warmColumn] * value);
                        warmRow = 0;
                    }
                    while (warmRow < rowCount) {
                        warmOperation();
                        transformedBounds[warmRow] = finite(transformedBounds[warmRow] + tableau[warmRow][warmColumn] * value);
                        warmRow++;
                    }
                }
                warmColumn++;
                warmRow = -1;
            }
            warmRow = 0;
            warmPhase = 4;
        }
        if (warmPhase == 4) {
            while (warmRow < rowCount) {
                warmOperation();
                tableau[warmRow][variables + 1] = transformedBounds[warmRow];
                warmRow++;
            }
            tableau[rowCount][variables + 1] = warmObjective;
            // The old phase-I objective is invalid after changing the RHS.
            Arrays.fill(tableau[rowCount + 1], 0);
            warmPhase = 5;
        }
        while (warmPhase == 5 && warmIterations < 8192) {
            int leaving = -1;
            for (int row = 0; row < rowCount; row++) {
                operation();
                if (tableau[row][variables + 1] < -EPSILON &&
                        (leaving < 0 || basic[row] < basic[leaving]))
                    leaving = row;
            }
            if (leaving < 0) {
                warmResult = optimum();
                warmPhase = 6;
                warmColumn = warmRow = 0;
                break;
            }
            int entering = -1;
            double ratio = 0;
            for (int column = 0; column <= variables; column++) {
                operation();
                if (nonbasic[column] == -1 || tableau[leaving][column] >= -EPSILON) continue;
                double next = finite(Math.max(0, tableau[rowCount][column]) / -tableau[leaving][column]);
                if (entering < 0 || next < ratio - EPSILON ||
                        Math.abs(next - ratio) <= EPSILON && nonbasic[column] < nonbasic[entering]) {
                    entering = column;
                    ratio = next;
                }
            }
            if (entering < 0) {
                // The leaving basis row is a numerical Farkas suggestion.
                // Exact callers still reconstruct a global integer consequence.
                var ray = new double[rowCount];
                if (basic[leaving] >= variables) ray[basic[leaving] - variables] = 1;
                for (int column = 0; column <= variables; column++) {
                    operation();
                    if (nonbasic[column] >= variables) ray[nonbasic[column] - variables] = Math.max(0, tableau[leaving][column]);
                }
                for (int row = 0; row < rowCount; row++) {
                    operation();
                    ray[row] = finite(ray[row] / rowScales[row]);
                }
                flush();
                return new Result(null, ray, true, charged, pivots);
            }
            warmIterations++;
            pivotThenYield(leaving, entering);
        }
        if (warmPhase == 5) throw new Stop();
        // Validation also resumes. A large sparse matrix must not repeatedly
        // redo its entire scan after the dual solve has already finished.
        while (warmColumn < variables) {
            operation();
            double value = warmResult.point()[warmColumn];
            if (!Double.isFinite(value) || value < -EPSILON) throw new Stop();
            warmColumn++;
        }
        while (warmRow < rowCount) {
            double sum = 0, magnitude = 1 + Math.abs(rightHandSides[warmRow]);
            for (var term : rows.get(warmRow).terms().entrySet()) {
                operation();
                double contribution = finite(term.getValue().doubleValue() / rowScales[warmRow] * warmResult.point()[term.getKey()]);
                sum = finite(sum + contribution);
                magnitude = finite(magnitude + Math.abs(contribution));
            }
            if (sum > rightHandSides[warmRow] + EPSILON * magnitude) throw new Stop();
            warmRow++;
            if (retainedCold && warmRow < rowCount && budget.yieldRequested()) {
                flush();
                throw new Pause();
            }
        }
        flush();
        var result = new Result(warmResult.point(), warmResult.dual(), false, charged, pivots);
        warmResult = null;
        return result;
    }

    /** Lift a completed feasible basis to a strict enlargement of its column domain.
     * A column is admitted nonbasic at zero. Row scaling must remain that of B.
     * This is a proposal only. Exact checks on every original recipe are unchanged. */
    private boolean extend(Session.Saved saved, List<ExactLinearProgram.Constraint> rows,
                        BigInteger[] objective, int[] oldToNew, long terms) {
        var old = saved.solver();
        int prior = old.variables, next = prior + 1, copied = 0;
        // A nonbasic slack requires a scaled column addition. An incomplete
        // lift cannot be resumed, so decline before building a large one.
        long estimate = (rowCount + 1L) * (prior + 2L) + terms * PlanningBudget.Operation.SCAN.ticks +
                2L * variables + rowCount + 1;
        for (int id : old.nonbasic) {
            operation();
            if (id < prior) continue;
            int r = id - prior;
            int added = rows.get(r).terms().size() - saved.matrix().get(r).terms().size();
            if (added < 0) throw new Stop();
            estimate += added * (rowCount + 1L);
        }
        long needed = (estimate + operations + OPERATIONS_PER_UNIT - 1) / OPERATIONS_PER_UNIT - charged;
        if (needed > budget.remainingWork()) return false;
        objectiveScale = old.objectiveScale;
        // Reuse pivot scratch for the inverse map. Slots through prior belong
        // to the existing tableau, including the nonbasic artificial variable.
        for (int c = 0; c < variables; c++) {
            operation();
            if (copied < prior && oldToNew[copied] == c) {
                if (!objective[c].equals(saved.objective()[copied])) throw new Stop();
                pivotColumns[c] = copied++;
            } else {
                if (next > variables) throw new Stop();
                nonbasic[next] = c;
                pivotColumns[c] = next++;
                objectiveScale = Math.max(objectiveScale, Math.abs(finite(objective[c].doubleValue())));
            }
        }
        if (copied != prior) throw new Stop();
        // Basic slacks are unit columns of B^-1. Every other slack is
        // represented by a tableau column, encoded here by its complement.
        int[] slack = new int[rowCount];
        double[] point = new double[prior];
        for (int r = 0; r < rowCount; r++) {
            operation();
            if (!rows.get(r).upper().equals(saved.matrix().get(r).upper()) ||
                    old.basic[r] < 0 || old.tableau[r][prior + 1] < -EPSILON) throw new Stop();
            rowScales[r] = old.rowScales[r];
            int id = old.basic[r];
            if (id >= prior) slack[id - prior] = r;
            else point[id] = old.tableau[r][prior + 1];
            basic[r] = id < prior ? oldToNew[id] : id - prior + variables;
        }
        for (int j = 0; j <= prior; j++) {
            operation();
            int id = old.nonbasic[j];
            if (id >= prior) slack[id - prior] = ~j;
            nonbasic[j] = id < 0 ? id : id < prior ? oldToNew[id] : id - prior + variables;
        }
        for (int r = 0; r <= rowCount; r++) {
            double ratio = r == rowCount ? old.objectiveScale / objectiveScale : 1;
            for (int j = 0; j <= prior; j++) {
                operation();
                tableau[r][j] = finite(old.tableau[r][j] * ratio);
            }
            operation();
            tableau[r][variables + 1] = finite(old.tableau[r][prior + 1] * ratio);
        }
        for (int j = prior + 1; j <= variables; j++) {
            operation();
            tableau[rowCount][j] = -finite(objective[nonbasic[j]].doubleValue() / objectiveScale);
        }
        for (int r = 0; r < rowCount; r++) {
            var before = saved.matrix().get(r).terms();
            double bound = finite(rows.get(r).upper().doubleValue() / rowScales[r]);
            double sum = 0, magnitude = 1 + Math.abs(bound);
            int matched = 0;
            for (var term : rows.get(r).terms().entrySet()) {
                for (int i = 0; i < PlanningBudget.Operation.SCAN.ticks; i++) operation();
                int key = term.getKey();
                if (key < 0 || key >= variables) throw new Stop();
                int j = pivotColumns[key];
                if (j < prior) {
                    if (!term.getValue().equals(before.get(j))) throw new Stop();
                    matched++;
                    if (point[j] != 0) {
                        double v = finite(term.getValue().doubleValue() / rowScales[r] * point[j]);
                        sum = finite(sum + v);
                        magnitude = finite(magnitude + Math.abs(v));
                    }
                    continue;
                }
                double a = finite(term.getValue().doubleValue() / rowScales[r]);
                int k = slack[r];
                if (k >= 0) tableau[k][j] = finite(tableau[k][j] + a);
                else for (int i = 0; i <= rowCount; i++) {
                    operation();
                    tableau[i][j] = finite(tableau[i][j] + tableau[i][~k] * a);
                }
            }
            if (matched != before.size() || sum > bound + EPSILON * magnitude) throw new Stop();
        }
        coldPhase = 3;
        return true;
    }

    private void initialize(List<ExactLinearProgram.Constraint> rows, BigInteger[] objective) {
        initialize(rows, objective, false);
    }

    private void initialize(List<ExactLinearProgram.Constraint> rows, BigInteger[] objective, boolean sparse) {
        for (int row = 0; row < rowCount; row++) {
            double scale = 1;
            for (var coefficient : rows.get(row).terms().values()) {
                operation();
                scale = Math.max(scale, Math.abs(finite(coefficient.doubleValue())));
            }
            rowScales[row] = scale;
            for (var term : rows.get(row).terms().entrySet()) {
                operation();
                if (term.getKey() < 0 || term.getKey() >= variables) throw new Stop();
                tableau[row][term.getKey()] = finite(term.getValue().doubleValue() / scale);
            }
            basic[row] = variables + row;
            // For a wide projection only relax violated or tight rows.
            // At x=0 the other rows already have slack. The worst deficit
            // therefore still supplies a feasible initial artificial basis.
            // At zero artificial value all original inequalities are back.
            // Leaving positive RHS rows untouched avoids phase-I fill.
            if (!sparse || rows.get(row).upper().signum() <= 0) tableau[row][variables] = -1;
            tableau[row][variables + 1] = finite(rows.get(row).upper().doubleValue() / scale);
        }
        double scale = 1;
        for (var coefficient : objective) {
            operation();
            scale = Math.max(scale, Math.abs(finite(coefficient.doubleValue())));
        }
        objectiveScale = scale;
        for (int column = 0; column < variables; column++) {
            operation();
            nonbasic[column] = column;
            tableau[rowCount][column] = -finite(objective[column].doubleValue() / scale);
        }
        nonbasic[variables] = -1;
        tableau[rowCount + 1][variables] = 1;
    }

    // Both one-shot and retained proposals follow the same phase I/II
    // equations and tie-breaking. Handoffs require a complete pivot.
    private Result solveRetained() {
        retainedCold = true;
        try { return solve(); }
        finally { retainedCold = false; }
    }

    private Result solve() {
        if (coldPhase == 0) {
            int worst = -1;
            for (int row = 0; row < rowCount; row++) {
                operation();
                if (worst < 0 || tableau[row][variables + 1] < tableau[worst][variables + 1]) worst = row;
            }
            if (worst >= 0 && tableau[worst][variables + 1] < -EPSILON) {
                coldPhase = 1;
                pivotThenYield(worst, variables);
            } else coldPhase = 3;
        }
        if (coldPhase == 1) {
            if (!simplex(rowCount + 1)) return null;
            if (tableau[rowCount + 1][variables + 1] < -EPSILON) {
                var dual = dual(rowCount + 1);
                flush();
                return new Result(null, dual, true, charged, pivots);
            }
            if (Math.abs(tableau[rowCount + 1][variables + 1]) > EPSILON) return null;
            coldPhase = 2;
            coldIterations = 0;
        }
        if (coldPhase == 2) {
            while (coldRow < rowCount) {
                int row = coldRow;
                if (basic[row] == -1) {
                    int chosen = -1;
                    for (int column = 0; column <= variables; column++) {
                        operation();
                        if (nonbasic[column] != -1 && Math.abs(tableau[row][column]) > EPSILON &&
                                (chosen < 0 || nonbasic[column] < nonbasic[chosen])) chosen = column;
                    }
                    if (chosen < 0) return null;
                    coldRow++;
                    pivotThenYield(row, chosen);
                } else coldRow++;
            }
            coldPhase = 3;
        }
        if (!simplex(rowCount)) return null;
        return optimum();
    }

    private boolean simplex(int objectiveRow) {
        while (coldIterations < 8192) {
            int entering = -1;
            for (int column = 0; column <= variables; column++) {
                operation();
                if (nonbasic[column] != -1 && tableau[objectiveRow][column] < -EPSILON &&
                        (entering < 0 || tableau[objectiveRow][column] < tableau[objectiveRow][entering] - EPSILON ||
                                Math.abs(tableau[objectiveRow][column] - tableau[objectiveRow][entering]) <= EPSILON &&
                                        nonbasic[column] < nonbasic[entering])) entering = column;
            }
            if (entering < 0) return true;
            int leaving = -1;
            double ratio = 0;
            for (int row = 0; row < rowCount; row++) {
                operation();
                if (tableau[row][entering] <= EPSILON) continue;
                double next = finite(tableau[row][variables + 1] / tableau[row][entering]);
                if (leaving < 0 || next < ratio - EPSILON ||
                        Math.abs(next - ratio) <= EPSILON && basic[row] < basic[leaving]) {
                    leaving = row;
                    ratio = next;
                }
            }
            if (leaving < 0) return false;
            coldIterations++;
            pivotThenYield(leaving, entering);
        }
        return false;
    }

    private void pivotThenYield(int row, int column) {
        pivot(row, column);
        if (retainedCold) {
            flush();
            if (budget.yieldRequested()) throw new Pause();
        }
    }

    private Result optimum() {
        var point = new double[variables];
        for (int row = 0; row < rowCount; row++) {
            operation();
            if (basic[row] >= 0 && basic[row] < variables) point[basic[row]] = tableau[row][variables + 1];
        }
        var dual = dual(rowCount);
        flush();
        return new Result(point, dual, false, charged, pivots);
    }

    private double[] dual(int objectiveRow) {
        var dual = new double[rowCount];
        for (int column = 0; column <= variables; column++) {
            operation();
            if (nonbasic[column] >= variables) {
                int row = nonbasic[column] - variables;
                // Undo both normalizations before suggesting a combination of
                // the caller's rows. Phase one uses its own unit objective.
                dual[row] = finite(tableau[objectiveRow][column] *
                        (objectiveRow == rowCount ? objectiveScale : 1) / rowScales[row]);
            }
        }
        return dual;
    }

    private void pivot(int row, int column) {
        double[] pivotRow = tableau[row];
        double pivot = finite(pivotRow[column]);
        if (Math.abs(pivot) < 1e-15) throw new Stop();
        pivots++;
        int columns = 0;
        // Scan the pivot row once. Sparse pivots do not need a full matrix
        // scan merely to rediscover the same zero columns in every row.
        for (int target = 0; target < variables + 2; target++) {
            operation();
            if (target != column && pivotRow[target] != 0) pivotColumns[columns++] = target;
        }
        for (int other = 0; other < rowCount + 2; other++) {
            operation();
            double[] values = tableau[other];
            if (other == row || values[column] == 0) continue;
            double factor = finite(values[column] / pivot);
            for (int index = 0; index < columns;) {
                // Keep the original check BEFORE each 256th scalar operation.
                // Between those boundaries, count locally so the hot cell loop
                // need not update the solver object or call operation each time.
                int batch = Math.min(columns - index, 255 - (int) (operations & 255));
                int end = index + batch;
                int visited = 0;
                try {
                    while (index < end) {
                        int target = pivotColumns[index++];
                        visited++;
                        values[target] = finite(values[target] - pivotRow[target] * factor);
                    }
                } finally {
                    // A non-finite cell still consumes its scalar operation,
                    // exactly as the original operation(); finite(...) order.
                    operations += visited;
                }
                if (index < columns) {
                    operation();
                    int target = pivotColumns[index++];
                    values[target] = finite(values[target] - pivotRow[target] * factor);
                }
            }
        }
        for (int target = 0; target < variables + 2; target++) if (target != column) {
            operation();
            pivotRow[target] = finite(pivotRow[target] / pivot);
        }
        for (int other = 0; other < rowCount + 2; other++) if (other != row) {
            operation();
            tableau[other][column] = finite(tableau[other][column] / -pivot);
        }
        pivotRow[column] = 1 / pivot;
        int previous = basic[row];
        basic[row] = nonbasic[column];
        nonbasic[column] = previous;
    }

    private static double finite(double value) {
        if (!Double.isFinite(value)) throw new Stop();
        return value;
    }

    private void operation() {
        if ((++operations & 255) == 0) flush();
    }

    private void flush() {
        // Scalar numerical operations are cheaper than exact rational pivots.
        // The shared work budget still checks time/cancellation every batch.
        long next = (operations + OPERATIONS_PER_UNIT - 1) / OPERATIONS_PER_UNIT;
        if (next > charged) {
            long delta = next - charged;
            charged = next;
            budget.charge(delta);
        } else budget.checkpoint();
    }
}
