// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Sparse revised simplex with product-form basis updates. Columns
 * remain sparse; only basis solves use dense vectors. Exact primal/dual checks
 * own the result. Refactorization yields without publishing a partial basis.
 */
final class ExactRevisedProgram implements AutoCloseable {
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();

    private record Eta(int pivot, int[] rows, ExactRational[] values, ExactRational divisor) {}

    private static final class Stop extends RuntimeException {

        Stop() {
            super(null, null, false, false);
        }
    }

    private final List<ExactLinearProgram.Constraint> rows;
    private final BigInteger[] objective;
    private final PlanningBudget budget;
    private final int n, m;
    private final List<Map<Integer, ExactRational>> columns = new ArrayList<>();
    private final List<Eta> updates = new ArrayList<>();
    private ExactSparseFactor factor;
    private int nextRefactor = 64, refactorizations;
    private long updateMemory;
    private int[] basic, signs;
    private BitSet occupied;
    private ExactRational[] values, dual, point, certificate;
    private int phase, pricing, entering = -1, cleanup;
    private long memory, work;
    private ExactLinearProgram.Result result;
    private boolean hot, feasibility;
    private WarmStart warming;

    static long workspace(int n, int m, long entries) {
        // Structural, slack and phase-I artificial columns share one index space.
        if (n < 0 || m < 0 || entries < 0 || n + 2L * m > Integer.MAX_VALUE - 8L)
            return Long.MAX_VALUE;
        long base = 4096L + 1024L * (n + 3L * m);
        return entries > (Long.MAX_VALUE - base) / 384L ? Long.MAX_VALUE : base + 384L * entries;
    }

    ExactRevisedProgram(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] objective, PlanningBudget budget) {
        this(variables, rows, objective, budget, null);
    }

    ExactRevisedProgram(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] objective, PlanningBudget budget, ExactLinearProgram.Basis ancestor) {
        this(variables, rows, objective, budget, ancestor, null);
    }

    ExactRevisedProgram(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] objective,
                        PlanningBudget budget, ExactLinearProgram.Basis ancestor, Match match) {
        this(variables, rows, objective, budget, ancestor, match, ExactLinearProgram.matrix(rows, budget, false).entries());
    }

    ExactRevisedProgram(int variables, List<ExactLinearProgram.Constraint> rows, BigInteger[] objective,
                        PlanningBudget budget, ExactLinearProgram.Basis ancestor, Match match, long entries) {
        n = variables;
        m = rows.size();
        this.budget = budget;
        long bytes = workspace(n, m, entries);
        if (bytes == Long.MAX_VALUE || !budget.tryReserve(bytes)) {
            this.rows = rows;
            this.objective = objective;
            result = ExactLinearProgram.Result.UNKNOWN;
            return;
        }
        memory = bytes;
        try {
            this.rows = ancestor == null ? rows : List.copyOf(rows);
            this.objective = ancestor == null || match != null && match.owns(ancestor, this.rows, objective)
                    ? objective : objective.clone();
        } catch (RuntimeException | Error failure) {
            budget.release(bytes);
            throw failure;
        }
        try {
            // With zero objective the slack basis is dual feasible for any
            // right-hand side. Start dual simplex here as well as on a warm
            // basis. No artificial columns or phase-one cleanup are needed.
            feasibility = true;
            basic = new int[m];
            signs = new int[m];
            values = new ExactRational[m];
            occupied = new BitSet();
            if (ancestor != null && ancestor.revised != null && ancestor.variables == n &&
                    ancestor.constraints.size() <= m && ancestor.revised.length == ancestor.constraints.size() &&
                    ancestor.objective.length == objective.length)
                warming = new WarmStart(ancestor, match, objective);
        } catch (Stop | ExactRational.PrecisionLimit limit) {
            finish(ExactLinearProgram.Result.UNKNOWN);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private int indexed, pricingEnd;
    private Iterator<Map.Entry<Integer, BigInteger>> indexing;
    private boolean initialized;
    private Pivot pivot;
    private Optimum verifying;
    private DualScan dualScan;

    private boolean initialize() {
        while (columns.size() < n) {
            work += charges.addTicks(budget.operation(PlanningBudget.Operation.SCAN, 0));
            if (objective[columns.size()].signum() != 0) feasibility = false;
            columns.add(new LinkedHashMap<>());
            if (budget.yieldRequested()) return false;
        }
        if (feasibility) phase = 4;
        while (indexed < m) {
            var row = rows.get(indexed);
            if (indexing == null) {
                charge();
                indexing = row.terms().entrySet().iterator();
            }
            while (indexing.hasNext()) {
                charge();
                var term = indexing.next();
                if (term.getValue().signum() != 0)
                    columns.get(term.getKey()).put(indexed, ExactRational.of(term.getValue()));
                if (budget.yieldRequested()) return false;
            }
            var upper = row.upper();
            boolean negative = !feasibility && upper.signum() < 0;
            signs[indexed] = negative ? -1 : 1;
            basic[indexed] = (negative ? n + m : n) + indexed;
            occupied.set(basic[indexed]);
            values[indexed++] = ExactRational.of(negative ? upper.negate() : upper);
            indexing = null;
            if (budget.yieldRequested()) return false;
        }
        return initialized = true;
    }

    boolean step() {
        if (result != null) return true;
        try {
            if (!initialized && !initialize()) return false;
            if (verifying != null) return verifying.step();
            if (dualScan != null) return dualScan.step();
            if (pivot != null) return pivot.step();
            if (warming != null) {
                if (warming.advance()) releaseWarmStart();
                return false;
            }
            if (pending != null) return stepFactor();
            if (pricingEnd == 0) charge();
            if (updates.size() >= nextRefactor) {
                nextRefactor += 64;
                pending = new FactorTrial(basic, Purpose.REFACTOR, 0);
                return false;
            }
            if (phase == 4) return dualStep();
            if (phase == 1) return cleanup();
            if (dual == null) {
                dual = dual();
                pricing = 0;
                entering = -1;
            }
            int total = phase == 0 ? n + 2 * m : n + m;
            // Preserve the logical pricing round across worker handoffs.
            if (pricingEnd == 0) pricingEnd = pricing + Math.min(64, total - pricing);
            while (pricing < pricingEnd) {
                charge();
                int id = pricing++;
                if (!occupied.get(id) && cost(id).subtract(dotColumn(id, dual)).signum() > 0) {
                    entering = id;
                    break;
                }
                if (pricing < pricingEnd && budget.yieldRequested()) return false;
            }
            pricingEnd = 0;
            if (entering < 0 && pricing < total) return false;
            if (entering < 0) {
                if (phase == 0) {
                    boolean artificial = false;
                    for (int r = 0; r < m; r++) if (basic[r] >= n + m && values[r].signum() > 0) artificial = true;
                    if (artificial) return certify("sparse_revised_phase_one", dual);
                    phase = 1;
                    dual = null;
                    return false;
                }
                verifying = new Optimum();
                return verifying.step();
            }
            ExactRational[] direction = column(entering);
            solve(direction);
            pivot = new Pivot(-1, entering, direction, null);
            dual = null;
            return pivot.step();
        } catch (Stop | ExactRational.PrecisionLimit limit) {
            point = null;
            return finish(ExactLinearProgram.Result.UNKNOWN);
        }
    }

    // An alignment belongs to exactly one immutable row order and parent.
    static final class Match {
        private final ExactLinearProgram.Basis ancestor;
        final List<ExactLinearProgram.Constraint> rows;
        private final CountLpMatch.Parent.CheckedCost checkedObjective;

        private Match(ExactLinearProgram.Basis ancestor, List<ExactLinearProgram.Constraint> rows,
                      CountLpMatch.Parent.CheckedCost checkedObjective) {
            this.ancestor = ancestor;
            this.rows = rows;
            this.checkedObjective = checkedObjective;
        }

        private boolean owns(ExactLinearProgram.Basis prior, List<ExactLinearProgram.Constraint> current, BigInteger[] cost) {
            return ancestor == prior && rows == current && checkedObjective != null && checkedObjective.same(cost);
        }
    }

    /** Inspect one row header or coefficient per cache scan. A sibling
     * may change one parameter, including both singleton bounds on it.
     * An extension must preserve the entire prefix, including its RHS. */
    static final class Alignment {
        private final ExactLinearProgram.Basis ancestor;
        private final List<ExactLinearProgram.Constraint> rows;
        private final CountLpMatch.Parent.CheckedCost checkedObjective;
        private int row;
        private Integer moved;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private Match result;

        Alignment(ExactLinearProgram.Basis ancestor, List<ExactLinearProgram.Constraint> rows,
                  CountLpMatch.Parent.CheckedCost checkedObjective) {
            this.ancestor = ancestor;
            this.rows = rows;
            this.checkedObjective = checkedObjective;
        }

        boolean next() {
            var saved = ancestor.constraints;
            if (saved == rows || row == saved.size()) {
                result = new Match(ancestor, rows, checkedObjective);
                return true;
            }
            var prior = saved.get(row);
            var current = rows.get(row);
            var left = prior.terms();
            if (terms == null) {
                if (!prior.upper().equals(current.upper())) {
                    if (saved.size() != rows.size()) return true;
                    int id = left.size() == 1 ? left.keySet().iterator().next() : -1;
                    if (moved != null && (id < 0 || id != moved)) return true;
                    moved = id;
                }
                if (left == current.terms()) {
                    row++;
                    return false;
                }
                if (left.size() != current.terms().size()) return true;
                terms = left.entrySet().iterator();
            } else {
                var term = terms.next();
                if (!term.getValue().equals(current.terms().get(term.getKey()))) return true;
            }
            if (!terms.hasNext()) {
                row++;
                terms = null;
            }
            return false;
        }

        Match result() { return result; }
    }

    // Standalone scope check. Scheduled callers retain the same cursor.
    static Match match(ExactLinearProgram.Basis ancestor, List<ExactLinearProgram.Constraint> rows, PlanningBudget budget) {
        if (ancestor == null || ancestor.revised == null || ancestor.constraints.size() != rows.size()) return null;
        var alignment = new Alignment(ancestor, List.copyOf(rows), null);
        do { budget.cacheScan(); } while (!alignment.next());
        return alignment.result();
    }

    private final class WarmStart {
        private final ExactLinearProgram.Basis ancestor;
        private Alignment alignment;
        private int cost, row;
        private final int[] ids = new int[m];

        WarmStart(ExactLinearProgram.Basis ancestor, Match match, BigInteger[] supplied) {
            if (match == null || match.ancestor != ancestor || match.rows != rows)
                alignment = new Alignment(ancestor, rows, null);
            else if (match.owns(ancestor, rows, supplied)) cost = objective.length;
            this.ancestor = ancestor.retain();
        }

        boolean advance() {
            budget.checkpoint();
            do {
                if (cost < objective.length) {
                    budget.cacheScan();
                    if (!Objects.equals(objective[cost], ancestor.objective[cost])) return true;
                    cost++;
                } else if (alignment != null) {
                    budget.cacheScan();
                    if (alignment.next()) {
                        if (alignment.result() == null) return true;
                        alignment = null;
                    }
                } else if (row < ancestor.revised.length) {
                    budget.cacheScan();
                    int id = ancestor.revised[row];
                    if (id < 0 || id >= n + ancestor.revised.length) return true;
                    ids[row++] = id;
                } else if (row < m) {
                    // Creating the new slack variables is model work.
                    charge();
                    ids[row] = n + row;
                    row++;
                } else {
                    pending = new FactorTrial(ids, Purpose.WARM, ancestor.revised.length);
                    return true;
                }
            } while (!budget.yieldRequested());
            return false;
        }
    }

    private void releaseWarmStart() {
        if (warming != null) warming.ancestor.close();
        warming = null;
    }

    boolean reconstruct(int[] proposal) {
        if (result != null || warming != null || pending != null || proposal == null || proposal.length != m ||
                !updates.isEmpty() || factor != null) return false;
        for (int id : proposal) if (id < 0 || id >= n + m) return false;
        pending = new FactorTrial(proposal.clone(), Purpose.PROPOSAL, 0);
        return true;
    }

    /** Fix primal violations while retaining dual feasibility. */
    private boolean dualStep() {
        if (dual == null) dual = dual();
        dualScan = new DualScan();
        return dualScan.step();
    }

    private final class DualScan {
        int row, column, leaving = -1, chosen = -1;
        ExactRational ratio;
        ExactRational[] inverseRow;

        boolean step() {
            while (row < m) {
                work += charges.addTicks(budget.operation(PlanningBudget.Operation.SCAN, 0));
                if (values[row].signum() < 0 && (leaving < 0 || basic[row] < basic[leaving])) leaving = row;
                row++;
                if (budget.yieldRequested()) return false;
            }
            if (leaving < 0) {
                dualScan = null;
                verifying = new Optimum();
                return verifying.step();
            }
            if (inverseRow == null) {
                inverseRow = new ExactRational[m];
                Arrays.fill(inverseRow, ExactRational.ZERO);
                inverseRow[leaving] = ExactRational.ONE;
                transpose(inverseRow);
            }
            while (column < n + m) {
                charge();
                int id = column++;
                if (!occupied.get(id)) {
                    var coefficient = dotColumn(id, inverseRow);
                    if (coefficient.signum() < 0) {
                        // With a zero objective every eligible ratio ties.
                        if (feasibility) { chosen = id; break; }
                        var reduced = cost(id).subtract(dotColumn(id, dual));
                        if (reduced.signum() > 0) return finish(ExactLinearProgram.Result.UNKNOWN);
                        var next = reduced.divide(coefficient);
                        if (chosen < 0 || next.compareTo(ratio) < 0) {
                            chosen = id;
                            ratio = next;
                        }
                    }
                }
                if (budget.yieldRequested()) return false;
            }
            dualScan = null;
            if (chosen < 0) return certify("sparse_dual_reoptimization", inverseRow);
            var direction = column(chosen);
            solve(direction);
            pivot = new Pivot(leaving, chosen, direction, values[leaving].divide(direction[leaving]));
            if (!feasibility) dual = null;
            return pivot.step();
        }
    }

    private boolean cleanup() {
        while (cleanup < m && basic[cleanup] < n + m) cleanup++;
        if (cleanup == m) {
            phase = 2;
            dual = null;
            return false;
        }
        for (int column = 0; column < n + m; column++) {
            charge();
            if (occupied.get(column)) continue;
            ExactRational[] direction = column(column);
            solve(direction);
            if (direction[cleanup].signum() != 0) {
                pivot = new Pivot(cleanup++, column, direction, ExactRational.ZERO);
                return pivot.step();
            }
        }
        // Redundant equality: its artificial basic value stays exactly zero
        // for every original/slack column and cannot acquire positive flow.
        cleanup++;
        return false;
    }

    private ExactRational cost(int column) {
        if (phase == 0) return column >= n + m ? ExactRational.ONE.negate() : ExactRational.ZERO;
        return column < n ? ExactRational.of(objective[column]) : ExactRational.ZERO;
    }

    private ExactRational[] column(int id) {
        ExactRational[] value = new ExactRational[m];
        Arrays.fill(value, ExactRational.ZERO);
        if (id < n) columns.get(id).forEach((r, coefficient) -> value[r] = coefficient);
        else value[(id - n) % m] = id < n + m ? ExactRational.ONE : ExactRational.ONE.negate();
        return value;
    }

    private ExactRational dotColumn(int id, ExactRational[] value) {
        if (id >= n) return id < n + m ? value[id - n] : value[id - n - m].negate();
        ExactRational sum = ExactRational.ZERO;
        for (var entry : columns.get(id).entrySet()) {
            charge();
            sum = sum.add(entry.getValue().multiply(value[entry.getKey()]));
        }
        return sum;
    }

    private void solve(ExactRational[] value) {
        if (factor != null) factor.solve(value, this::charge);
        else for (int i = 0; i < m; i++) if (signs[i] < 0) value[i] = value[i].negate();
        for (Eta eta : updates) {
            charge();
            ExactRational pivot = value[eta.pivot].divide(eta.divisor);
            if (pivot.signum() != 0) for (int i = 0; i < eta.rows.length; i++) {
                charge();
                int row = eta.rows[i];
                if (row != eta.pivot) value[row] = value[row].subtract(eta.values[i].multiply(pivot));
            }
            value[eta.pivot] = pivot;
        }
    }

    private ExactRational[] dual() {
        ExactRational[] value = new ExactRational[m];
        if (feasibility) {
            Arrays.fill(value, ExactRational.ZERO);
            return value;
        }
        for (int i = 0; i < m; i++) value[i] = cost(basic[i]);
        transpose(value);
        return value;
    }

    private void transpose(ExactRational[] value) {
        for (int e = updates.size() - 1; e >= 0; e--) {
            Eta eta = updates.get(e);
            ExactRational pivot = value[eta.pivot];
            for (int i = 0; i < eta.rows.length; i++) {
                charge();
                int row = eta.rows[i];
                if (row != eta.pivot) pivot = pivot.subtract(eta.values[i].multiply(value[row]));
            }
            value[eta.pivot] = pivot.divide(eta.divisor);
        }
        if (factor != null) factor.transpose(value, this::charge);
        else for (int i = 0; i < m; i++) if (signs[i] < 0) value[i] = value[i].negate();
    }

    private enum Purpose { WARM, PROPOSAL, REFACTOR }
    private FactorTrial pending;
    private boolean rejected;

    boolean proposalRejected() { return rejected; }

    // A tentative factor owns its fill and substitution vector. Only a
    // complete solve can replace the live basis, prices and eta chain.
    private final class FactorTrial implements AutoCloseable {
        private final int[] ids;
        private final Purpose purpose;
        private final int inherited;
        private final List<Map<Integer, ExactRational>> basis = new ArrayList<>(m);
        private ExactSparseFactor candidate;
        private ExactSparseFactor.Application apply;
        private ExactRational[] primal;
        private int rhs;
        private boolean advanced;

        FactorTrial(int[] ids, Purpose purpose, int inherited) {
            this.ids = ids;
            this.purpose = purpose;
            this.inherited = inherited;
        }

        private boolean pay() {
            if (advanced && budget.yieldRequested()) return false;
            charge();
            return advanced = true;
        }

        private boolean serve() {
            if (advanced && budget.yieldRequested()) return false;
            budget.dispatch();
            return advanced = true;
        }

        boolean advance() {
            advanced = false;
            while (basis.size() < m) {
                if (!pay()) return false;
                int id = ids[basis.size()];
                basis.add(id < n ? columns.get(id) :
                        Map.of((id - n) % m, id < n + m ? ExactRational.ONE : ExactRational.ONE.negate()));
            }
            if (candidate == null) candidate = new ExactSparseFactor(basis, budget);
            if (!candidate.advance(this::pay)) return false;
            if (!candidate.ready()) return true;
            if (purpose == Purpose.REFACTOR) {
                updates.clear();
                budget.release(updateMemory);
                memory -= updateMemory;
                updateMemory = 0;
                nextRefactor = 64;
                refactorizations++;
            } else {
                if (primal == null) primal = new ExactRational[m];
                while (rhs < m) {
                    if (!pay()) return false;
                    primal[rhs] = ExactRational.of(rows.get(rhs).upper());
                    rhs++;
                }
                if (apply == null) apply = candidate.new Application(primal, false);
                if (!apply.advance(this::pay, this::serve)) return false;
                if (purpose == Purpose.PROPOSAL && Arrays.stream(primal).anyMatch(value -> value.signum() < 0))
                    return true;
                basic = ids;
                values = primal;
                occupied.clear();
                for (int id : basic) occupied.set(id);
                dual = null;
                hot = purpose == Purpose.WARM;
                phase = hot ? 4 : 2;
                if (hot) budget.note("count_sparse_reuse", "ancestor_rows=" + inherited + "; added_rows=" + (m - inherited));
                else budget.note("count_numeric_reconstruction", "exact_primal_basis; rational_optimization_continues");
            }
            if (factor != null) factor.close();
            factor = candidate;
            candidate = null;
            return true;
        }

        @Override public void close() {
            if (candidate != null) candidate.close();
        }
    }

    private boolean stepFactor() {
        try {
            if (!pending.advance()) return false;
        } catch (ExactRational.PrecisionLimit declined) {
            // A rejected update leaves the previous exact dictionary intact.
        }
        rejected = pending.purpose == Purpose.PROPOSAL && factor == null;
        pending.close();
        pending = null;
        return rejected && finish(ExactLinearProgram.Result.UNKNOWN);
    }

    // Once a pivot starts no refactor, warm export or other pricing pass
    // observes the partly updated basic values. Commit IDs and eta together.
    private final class Pivot {
        private final ExactRational[] direction;
        private final int entering;
        private int leaving, row, at;
        private ExactRational distance;
        private int[] positions;
        private ExactRational[] coefficients;

        Pivot(int leaving, int entering, ExactRational[] direction, ExactRational distance) {
            this.leaving = leaving;
            this.entering = entering;
            this.direction = direction;
            this.distance = distance;
        }

        boolean step() {
            if (positions == null) {
                if (distance == null || row > 0) {
                    while (row < m) {
                        charge();
                        int r = row++;
                        if (direction[r].signum() > 0) {
                            var next = values[r].divide(direction[r]);
                            if (leaving < 0 || next.compareTo(distance) < 0 ||
                                    next.equals(distance) && basic[r] < basic[leaving]) {
                                leaving = r;
                                distance = next;
                            }
                        }
                        if (budget.yieldRequested()) return false;
                    }
                    if (leaving < 0) return finish(phase == 0 ? ExactLinearProgram.Result.UNKNOWN :
                            ExactLinearProgram.Result.UNBOUNDED);
                }
                int size = 0;
                for (var value : direction) if (value.signum() != 0) size++;
                long bytes = 256L + 768L * size;
                if (!budget.tryReserve(bytes)) throw new Stop();
                memory += bytes;
                updateMemory += bytes;
                positions = new int[size];
                coefficients = new ExactRational[size];
                row = 0;
            }
            while (row < m) {
                charge();
                int r = row++;
                if (direction[r].signum() != 0) {
                    positions[at] = r;
                    coefficients[at++] = direction[r];
                }
                values[r] = values[r].subtract(distance.multiply(direction[r]));
                if (phase != 4 && values[r].signum() < 0) throw new IllegalStateException("Negative revised basic value");
                if (budget.yieldRequested()) return false;
            }
            values[leaving] = distance;
            updates.add(new Eta(leaving, positions, coefficients, direction[leaving]));
            occupied.clear(basic[leaving]);
            occupied.set(entering);
            basic[leaving] = entering;
            pivot = null;
            return false;
        }
    }

    private final class Optimum {
        int row, variable;
        ExactRational primal = ExactRational.ZERO, bound = ExactRational.ZERO, sum = ExactRational.ZERO;
        Iterator<Map.Entry<Integer, BigInteger>> terms;
        Iterator<Map.Entry<Integer, ExactRational>> column;

        Optimum() {
            point = new ExactRational[n];
            Arrays.fill(point, ExactRational.ZERO);
            for (int r = 0; r < m; r++) if (basic[r] < n) point[basic[r]] = values[r];
        }

        boolean step() {
            while (row < m) {
                if (dual[row].signum() < 0) return finish(ExactLinearProgram.Result.UNKNOWN);
                if (terms == null) terms = rows.get(row).terms().entrySet().iterator();
                while (terms.hasNext()) {
                    charge();
                    var term = terms.next();
                    sum = sum.add(ExactRational.of(term.getValue()).multiply(point[term.getKey()]));
                    if (budget.yieldRequested()) return false;
                }
                var upper = ExactRational.of(rows.get(row).upper());
                if (sum.compareTo(upper) > 0) return finish(ExactLinearProgram.Result.UNKNOWN);
                bound = bound.add(dual[row++].multiply(upper));
                terms = null;
                sum = ExactRational.ZERO;
            }
            while (variable < n) {
                if (point[variable].signum() < 0) return finish(ExactLinearProgram.Result.UNKNOWN);
                if (column == null) {
                    charge();
                    column = columns.get(variable).entrySet().iterator();
                }
                while (column.hasNext()) {
                    charge();
                    var term = column.next();
                    sum = sum.add(term.getValue().multiply(dual[term.getKey()]));
                    if (budget.yieldRequested()) return false;
                }
                var cost = ExactRational.of(objective[variable]);
                if (sum.compareTo(cost) < 0) return finish(ExactLinearProgram.Result.UNKNOWN);
                primal = primal.add(point[variable++].multiply(cost));
                sum = ExactRational.ZERO;
                column = null;
                if (variable < n && budget.yieldRequested()) return false;
            }
            return finish(primal.equals(bound) ? ExactLinearProgram.Result.OPTIMAL : ExactLinearProgram.Result.UNKNOWN);
        }
    }

    private boolean certify(String scope, ExactRational[] weights) {
        var proof = CountProof.certificate(scope, n, rows, List.of(), weights, true);
        long before = budget.threadTicks();
        CountProof.Verdict verdict;
        try {
            verdict = CountProof.replay(proof, budget, CountProof::verify);
        } finally {
            work += charges.add(budget, before);
        }
        if (verdict != CountProof.Verdict.VERIFIED) return finish(ExactLinearProgram.Result.UNKNOWN);
        certificate = weights.clone();
        budget.exportProof(sink -> sink.add(proof));
        return finish(ExactLinearProgram.Result.INFEASIBLE);
    }

    private void charge() {
        budget.charge(1);
        work++;
    }

    private boolean finish(ExactLinearProgram.Result outcome) {
        result = outcome;
        budget.note("count_sparse_lp", outcome + "; variables=" + n + "; rows=" + m + "; basis_updates=" + updates.size() + "; refactors=" + refactorizations + "; work=" + work + "; bytes=" + (memory + (factor == null ? 0 : factor.bytes())));
        return true;
    }

    ExactLinearProgram.Result result() {
        return result;
    }

    ExactRational[] point() {
        return result == ExactLinearProgram.Result.OPTIMAL ? point.clone() : null;
    }

    ExactRational[] certificate() {
        return result == ExactLinearProgram.Result.INFEASIBLE ? certificate.clone() : null;
    }

    ExactRational[] optimumDual() {
        return result == ExactLinearProgram.Result.OPTIMAL ? dual.clone() : null;
    }

    boolean hot() {
        return hot;
    }

    ExactLinearProgram.Basis snapshot() {
        if (result != ExactLinearProgram.Result.OPTIMAL) return null;
        // Validate the basis IDs and retain the ordered rows, costs and
        // indices. A future branch gets no claim on a live search's memory.
        long scans = n + 3L * m;
        if (scans > Integer.MAX_VALUE || !budget.tryCacheScan((int) scans) ||
                Arrays.stream(basic).anyMatch(id -> id >= n + m)) return null;
        long bytes = 256L + 64L * n + 32L * m;
        if (!budget.tryReserveSpare(bytes)) return null;
        try {
            var saved = new ExactLinearProgram.Basis(n, List.copyOf(rows), objective, basic, budget, bytes);
            budget.checkpoint();
            return saved;
        } catch (RuntimeException | Error failure) {
            budget.release(bytes);
            throw failure;
        }
    }

    @Override
    public void close() {
        indexing = null;
        verifying = null;
        pivot = null;
        dualScan = null;
        releaseWarmStart();
        if (pending != null) pending.close();
        pending = null;
        if (factor != null) factor.close();
        factor = null;
        budget.release(memory);
        memory = 0;
    }
}
