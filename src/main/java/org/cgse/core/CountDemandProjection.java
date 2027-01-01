// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.util.*;

/** Optional affine source projection. Every result is checked against the original
 * integer rows; an equality choice, floating point result or cutoff proves nothing. */
final class CountDemandProjection implements AutoCloseable {
    private final PlanningBudget.Charges charges = new PlanningBudget.Charges();
    private record Edge(int row, BigInteger coefficient) {}
    private static final class Limit extends RuntimeException {}
    private final int variables;
    private final boolean repairPivots;
    private final List<ExactLinearProgram.Constraint> original;
    private List<ExactLinearProgram.Constraint> proposal;
    private final boolean roundingGuard;
    private final PlanningBudget budget;
    private long memory, work, projectionBase;
    private List<Edge>[] columns;
    @SuppressWarnings("unchecked")
    private void allocateColumns() { columns = (List<Edge>[]) new List<?>[variables]; }
    private List<Edge> edges(int v) { return columns[v] == null ? List.of() : columns[v]; }
    // While its only supplier has no ceiling, a material can tighten
    // just that supplier's lower bound. Keep the consumer side current
    // instead of summing all its inputs on each pass around a cycle.
    private int[] supplier, cause;
    private BigInteger[] demand;
    private long activityBytes;
    private double[] gain;
    private final ArrayDeque<Integer> queue = new ArrayDeque<>();
    private final BitSet queued = new BitSet();
    private BigInteger[] low, high, counts, debts, result;
    private int[] canonical, pivot, freeIndex;
    private final List<Integer> free = new ArrayList<>();
    private final List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
    private final List<int[]> blocks = new ArrayList<>();
    private static final int TERM_BYTES = 768;
    private Map<Integer, Map<Integer, ExactRational>> expressions = new LinkedHashMap<>();
    private Map<Integer, Map<Integer, ExactRational>> retained;
    private List<List<Integer>> dependents;
    private final BitSet equalities = new BitSet();
    private final BitSet inCoupledBlock = new BitSet();
    private BitSet relaxedStock;
    private final BitSet nonnegative = new BitSet();
    private final LinkedHashMap<ExactLinearProgram.RowKey, BigInteger> projected = new LinkedHashMap<>();
    private final Map<ExactLinearProgram.RowKey, List<Integer>> projectedRoots = new LinkedHashMap<>();
    private final Map<Integer, ExactLinearProgram.Constraint> neutralRows = new HashMap<>();
    private List<ExactLinearProgram.Constraint> reduced;
    private BigInteger[] costs;
    private final CountNumericRelaxation.Projection numeric;
    private long entries;
    private CountDemandProjection roundingRetry;
    private CoupledBlock coupled;
    private AlgorithmRequests.Handle<BigInteger[]> residual;
    private BigInteger[] roundingSeed;
    private BigInteger[] floorSeed;
    private int projectedRows;
    private boolean comparing;
    private long roundingSeedMemory;
    private long neutralMemory;
    private int phase, block, cursor, validation;
    private long updates;
    private final CountDemandOrbit orbit;
    private static final int REPAIR_FEEDBACK = 10, RESUME_AFFINE = 11;
    private boolean useFixedStock;
    private ProjectionRows projectionRows;
    private Coordinates coordinates;
    private boolean done, stockPivoted;

    CountDemandProjection(int variables, List<ExactLinearProgram.Constraint> rows,
                          PlanningBudget budget) {
        this(variables, rows, budget, false);
    }

    CountDemandProjection(int variables, List<ExactLinearProgram.Constraint> rows,
                          PlanningBudget budget, boolean wideProjection) {
        this(variables, rows, budget, wideProjection, null);
    }

    private CountDemandProjection(int variables, List<ExactLinearProgram.Constraint> rows,
                                  PlanningBudget budget, boolean wideProjection, BitSet active) {
        repairPivots = wideProjection;
        numeric = new CountNumericRelaxation.Projection(budget, wideProjection);
        this.variables = variables; original = proposal = rows; roundingGuard = active != null;
        this.budget = budget;
        orbit = new CountDemandOrbit(budget);
        if (variables <= 0 || variables > Integer.MAX_VALUE - 8 || rows.size() > Integer.MAX_VALUE - 8) { done = true; return; }
        setup = new Setup(active);
    }

    // Entry, retries and repairs use the same incidence builder. No partially
    // built columns or queue can be consumed by propagation.
    private Setup setup;
    private final class Setup {
        private final BitSet active;
        private long entries;
        private int measured, guarded, row, producer;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private BigInteger margin;
        private BigInteger[] seed;

        Setup(BitSet active) { this.active = active; }

        boolean step() {
            while (measured < original.size()) {
                var constraint = original.get(measured++);
                hit();
                entries += constraint.terms().size();
                bounded(constraint.upper());
                if (budget.yieldRequested()) return false;
            }
            if (low == null) {
                long base = 4096L + 512L * variables + 256L * original.size();
                if (entries > (Long.MAX_VALUE - base) / 128L) throw new Limit();
                reserve(base + 128L * entries);
                if (roundingGuard) {
                    reserve(256L * original.size() + 128L * entries);
                    proposal = new ArrayList<>(original.size());
                }
                long bytes = 128L + 352L * original.size();
                if (budget.tryReserve(bytes)) {
                    memory += bytes;
                    activityBytes = bytes;
                    demand = new BigInteger[original.size()];
                    supplier = new int[original.size()];
                    cause = new int[original.size()];
                }
                low = new BigInteger[variables];
                high = new BigInteger[variables];
                Arrays.fill(low, BigInteger.ZERO);
                allocateColumns();
            }
            // A stricter proposal to allow slack for rounding. The unmodified
            // original remains authoritative for repair and validation.
            while (roundingGuard && guarded < original.size()) {
                var constraint = original.get(guarded);
                if (terms == null) {
                    terms = constraint.terms().entrySet().iterator();
                    margin = BigInteger.ZERO;
                    if (!terms.hasNext()) hit();
                }
                while (terms.hasNext()) {
                    var term = terms.next();
                    hit();
                    if (term.getValue().signum() > 0 && active.get(term.getKey()))
                        margin = margin.add(term.getValue());
                    if (budget.yieldRequested()) return false;
                }
                BigInteger upper = constraint.upper().subtract(margin.multiply(BigInteger.valueOf(4)));
                bounded(upper);
                proposal.add(new ExactLinearProgram.Constraint(constraint.terms(), upper));
                terms = null;
                guarded++;
                if (budget.yieldRequested()) return false;
            }
            while (row < proposal.size()) {
                var constraint = proposal.get(row);
                if (terms == null) {
                    terms = constraint.terms().entrySet().iterator();
                    producer = -1;
                    if (!terms.hasNext()) hit();
                }
                while (terms.hasNext()) {
                    var t = terms.next();
                    if (t.getValue().signum() < 0) producer = producer == -1 ? t.getKey() : -2;
                    hit();
                    bounded(t.getValue());
                    if (t.getKey() < 0 || t.getKey() >= variables) throw new Limit();
                    int v = t.getKey();
                    if (columns[v] == null) columns[v] = new ArrayList<>();
                    columns[v].add(new Edge(row, t.getValue()));
                    if (budget.yieldRequested()) return false;
                }
                terms = null;
                int id = row++;
                if (demand != null) {
                    supplier[id] = producer;
                    if (producer >= 0) {
                        cause[id] = -1;
                        demand[id] = constraint.upper().negate();
                        if (demand[id].signum() <= 0) continue;
                    }
                }
                enqueue(id);
                if (budget.yieldRequested()) return false;
            }
            if (seed != null) {
                discardActivity();
                beginOriginalRepair(seed);
                phase = 5;
            }
            return true;
        }
    }


    /** Preserve hints within this funded search only. A priced refill
     * can prefer a different split, so it always reprices from scratch. */
    CountDemandProjection reuseStockChoices() {
        if (!done) relaxedStock = new BitSet(variables);
        return this;
    }

    boolean step() {
        if (done) return true;
        long visitStart = budget.threadTicks(); String detail = budget.failureDetail();
        try {
            if (checking != null || endpointCursor != 0) {
                checkPoint();
                return done;
            }
            if (objective != null) {
                if (objective.step()) { objective = null; phase = 4; }
                return false;
            }
            if (restoring != null) {
                if (restoring.step()) {
                    restoring = null;
                    phase = 5;
                    beginRepair();
                }
                return false;
            }
            if (setup != null) {
                if (setup.step()) setup = null;
                return false;
            }
            if (projectionRows != null) {
                if (projectionRows.step()) projectionRows = null;
                return false;
            }
            if (coordinates != null) {
                if (coordinates.step()) coordinates = null;
                return false;
            }
            if (roundingRetry != null) {
                if (roundingRetry.step()) {
                    result = roundingRetry.result(); roundingRetry.close(); roundingRetry = null;
                    if (result != null || roundingSeed == null) done = true;
                    else {
                        residual = budget.requests.request(new AlgorithmRequests.Provider<>(budget,
                                CountDemandResidual.ID, () -> new CountDemandResidual(original, roundingSeed, budget)));
                    }
                }
                return done;
            }
            if (residual != null) {
                if (residual.step()) { result = residual.result(); done = true; }
                return done;
            }
            if (propagation.pending()) {
                propagation.advance();
                return false;
            }
            if (repairIndex != null) {
                try {
                    if (repairIndex.step()) repairIndex = null;
                } catch (Limit failure) {
                    repairIndex = null;
                    if (phase != REPAIR_FEEDBACK) throw failure;
                    leaveFeedbackRepair();
                }
                return false;
            }
            if (phase == REPAIR_FEEDBACK) {
                repairFeedback();
                return false;
            }
            budget.checkpoint();
            switch (phase) {
                case 0 -> {
                    if (!queue.isEmpty() && !stalled()) propagateNext();
                    else {
                        queue.clear();
                        queued.clear();
                        if (feedback != null && !roundingGuard && feedback.jumped()) {
                            if (demand != null && boundColumns < variables - boundColumns) {
                                endpoint = new BigInteger[variables];
                                phase = 9;
                            } else {
                                discardActivity();
                                phase = 7;
                            }
                        } else if (repairPivots && !roundingGuard && stalled()) missedFeedbackPoint();
                        else resumeProjection();
                    }
                }
                case 1 -> {
                    if (coupled != null) {
                        if (coupled.step()) {
                            coupled.close();
                            coupled = null;
                        }
                    } else if (block < blocks.size()) { hit(); eliminate(blocks.get(block++)); }
                    else {
                        retained = null;
                        cursor = 0;
                        phase = 2;
                    }
                }
                case 2 -> {
                    if (cursor < rows.size()) {
                        // The eliminated equalities already hold identically
                        // in the rational expressions. Substituting them again
                        // can build a wide intermediate just to obtain 0 <= 0.
                        budget.charge(1);
                        int r = cursor++;
                        if (!equalities.get(r)) project(rows.get(r));
                    }
                    else { cursor = 0; phase = 3; }
                }
                case 3 -> {
                    if (cursor < variables) {
                        budget.charge(1);
                        int v = cursor++;
                        if (canonical[v] == v && pivot[v] >= 0) {
                            var source = expressions.get(v);
                            if (nonnegative.get(v) || positiveExpression(source)) break;
                            var expression = new LinkedHashMap<Integer, ExactRational>();
                            add(expression, source, ExactRational.ONE.negate());
                            if (repairPivots && expression.size() == 1 &&
                                    expression.getOrDefault(-1, ExactRational.ZERO).signum() > 0) {
                                releasePivot(v);
                                return false;
                            }
                            constrain(expression, BigInteger.ZERO);
                        }
                    } else objective = new Objective();
                }
                case 4 -> {
                    if (free.isEmpty()) { restoring = new Restore(new double[0]); break; }
                    var answer = numeric.solve(reduced, costs, entries);
                    if (answer == null) {
                        if (!numeric.pending()) throw new Limit();
                    } else if (answer.point() == null || answer.phaseOneInfeasible()) {
                        if (releaseNumericalAssumption(answer.dual())) return false;
                        throw new Limit();
                    }
                    else {
                        restoring = new Restore(answer.point());
                        numeric.close();
                    }
                }
                case 5 -> {
                    if (sweep != null) {
                        if (sweep.step()) { validation = 0; phase = 6; }
                    } else if (tail != null && !tail.complete()) {
                        budget.charge(1);
                        tail.preparing();
                        return false;
                    } else if (queued.isEmpty() && tail != null && tail.pending()) {
                        budget.charge(1);
                        int row = tail.nextRow();
                        if (row >= 0) repair(row);
                    } else if (queued.isEmpty()) {
                        orbit.close();
                        validation = 0;
                        phase = 6;
                    } else if (!sweepTried && !mixed && free.isEmpty() && updates >= variables) {
                        sweepTried = true;
                        orbit.close();
                        long bytes = 2048L + 1040L * original.size() + 24L * variables;
                        if (budget.tryReserve(bytes)) {
                            memory += bytes;
                            sweep = new ForcedSweep();
                        }
                    } else if (repairOrder != null && !tailTried && updates >= variables) {
                        tailTried = true;
                        orbit.close();
                        long bytes = CountTailOrder.bytes(variables, original.size());
                        if (budget.tryReserve(bytes)) {
                            memory += bytes;
                            tail = new CountTailOrder(variables, original.size(),
                                    i -> supplier[i] < 0 ? CountTailOrder.SHARED : supplier[i],
                                    i -> original.get(i).terms().keySet());
                        }
                    } else {
                        budget.charge(1);
                        int row = repairOrder == null ? pop() : repairOrder.next();
                        if (!defer(row)) repair(row);
                    }
                }
                case 6, 7 -> checkPoint();
                case 9 -> checkResidualOrigin();
                case 8 -> { restoreFloor(); phase = 5; }
                case RESUME_AFFINE -> resumeProjection();
                default -> throw new IllegalStateException("projection phase");
            }
        } catch (Limit | ExactRational.PrecisionLimit ignored) {
            budget.failureDetail(detail);
            orbit.close();
            if (comparing || !retryRounding()) done = true;
        } finally { work += charges.add(budget, visitStart); }
        return done;
    }

    private CountLowerCycle feedback;
    private long propagated, lastActivation;
    private int boundColumns;
    private BigInteger[] endpoint;
    private boolean sharedOutputs;

    /**
     * Projection only uses the bounds to select a basis and seed the
     * candidate. Once a complete pass has failed to activate a new
     * producer or a finite ceiling, let elimination handle the remaining
     * feedback. A partially propagated bound stays valid. The replay
     * below still checks every original inequality.
     */
    private boolean stalled() {
        return feedback != null && propagated - lastActivation > proposal.size();
    }

    private void discardActivity() {
        if (activityBytes == 0) return;
        budget.release(activityBytes);
        memory -= activityBytes;
        activityBytes = 0;
        demand = null;
        supplier = cause = null;
    }

    private void propagateNext() {
        int id = pop();
        // A finite ceiling can also propagate back to consumers. Once
        // one is set we use the general two-sided row for all later visits.
        if (demand != null && supplier[id] >= 0 && high[supplier[id]] == null) {
            propagated++;
            var row = proposal.get(id);
            int v = supplier[id];
            if (feedback != null) {
                feedback.beginRow();
                if (cause[id] >= 0) feedback.observe(cause[id], false);
            }
            hit();
            var next = CheckedAmounts.ceilDiv(demand[id], row.terms().get(v).negate());
            if (next.compareTo(low[v]) > 0) {
                tighten(id, v, false, next);
                propagation.advance();
            }
            return;
        }
        propagation.start(id);
    }

    // No following row can consume a partially posted bound. Reuse one
    // cursor even in the hot single-supplier case.
    private final Propagation propagation = new Propagation();
    private final class Propagation {
        private int id, unknown, variable = -1, edge;
        private boolean upper;
        private BigInteger minimum, slack, delta;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;

        boolean pending() { return variable >= 0 || terms != null; }

        void start(int id) {
            this.id = id;
            propagated++;
            minimum = BigInteger.ZERO;
            slack = null;
            unknown = -1;
            terms = proposal.get(id).terms().entrySet().iterator();
            if (feedback != null) feedback.beginRow();
            advance();
        }

        void advance() {
            do {
                if (variable >= 0) {
                    var list = edges(variable);
                    if (edge < list.size()) {
                        hit();
                        var link = list.get(edge++);
                        var a = link.coefficient();
                        if (upper ? a.signum() >= 0 : a.signum() <= 0) continue;
                        int r = link.row();
                        if (delta != null && supplier[r] >= 0 && high[supplier[r]] == null) {
                            demand[r] = CountBounds.addProduct(demand[r], a, delta);
                            cause[r] = variable;
                            if (demand[r].signum() <= 0) continue;
                        }
                        enqueue(r);
                        continue;
                    }
                    variable = -1;
                }
                if (terms == null) return;
                if (!terms.hasNext()) {
                    terms = null;
                    if (slack != null) return;
                    var row = proposal.get(id);
                    if (unknown >= 0) {
                        if (minimum.compareTo(row.upper()) <= 0) return;
                        hit();
                        var next = CountBounds.lowerQuotient(row.upper().subtract(minimum), row.terms().get(unknown));
                        if (next.compareTo(low[unknown]) > 0) tighten(id, unknown, false, next);
                    } else {
                        if (minimum.compareTo(row.upper()) > 0) throw new Limit();
                        slack = row.upper().subtract(minimum);
                        terms = row.terms().entrySet().iterator();
                    }
                    continue;
                }
                var term = terms.next();
                hit();
                int v = term.getKey();
                var a = term.getValue();
                if (slack != null) {
                    BigInteger next = CountBounds.tightenedEnd(slack, a, low[v], high[v]);
                    if (next != null) tighten(id, v, a.signum() > 0, next);
                } else if (a.signum() != 0) {
                    BigInteger x = a.signum() > 0 ? low[v] : high[v];
                    if (feedback != null && x != null) feedback.observe(v, a.signum() < 0);
                    if (x != null) minimum = CountBounds.addProduct(minimum, a, x);
                    else if (unknown < 0) unknown = v;
                    else { terms = null; return; } // two unbounded terms
                }
            } while (!budget.yieldRequested());
        }
    }

    private void tighten(int id, int v, boolean upper, BigInteger next) {
        bounded(next);
        // Record causes from the first changed endpoint. Waiting for a
        // second visit leaves an empty history exactly when the inactivity
        // test is about to hand the rows off to matrix elimination.
        if (feedback == null) {
            long bytes = CountLowerCycle.bytes(variables);
            if (budget.tryReserve(bytes)) {
                memory += bytes;
                feedback = new CountLowerCycle(proposal, low, high, budget, this::hit, null);
            }
        }
        var previous = low[v];
        if (previous.signum() == 0 && high[v] == null) boundColumns++;
        if (upper ? high[v] == null : previous.signum() == 0) lastActivation = propagated;
        if (upper) high[v] = next;
        else low[v] = next;
        if (feedback != null) {
            // Reject only this optional projection, including any rounding
            // guard. No conflict is exported to the parent problem.
            if (feedback.update(v, upper, id, propagated)) throw new Limit();
            bounded(upper ? high[v] : low[v]);
        }
        // Use the final endpoint, including any jump across a feedback
        // cycle. The producer itself is excluded from the consumer sum.
        propagation.delta = demand != null && !upper ? low[v].subtract(previous) : null;
        propagation.variable = v;
        propagation.edge = 0;
        propagation.upper = upper;
    }

    /**
     * A signed cycle can close against a mix of stock maxima and production
     * minima. Try the most recently tightened ends as a complete point. The
     * row replay is mandatory even if all the cycles projected exactly.
     * A failed guess leaves the affine search and rounding repair intact.
     */
    private void checkPoint() {
        if (phase == 7 && (endpoint == null || endpointCursor > 0)) {
            if (endpoint == null) endpoint = new BigInteger[variables];
            while (endpointCursor < variables) {
                hit();
                endpoint[endpointCursor] = feedback.preferred(endpointCursor);
                if (++endpointCursor < variables && budget.yieldRequested()) return;
            }
            endpointCursor = 0;
        }
        if (validation < original.size()) {
            if (checking == null) checking = new CheckRow(original.get(validation), phase == 7 ? endpoint : counts);
            if (!checking.step()) return;
            boolean valid = checking.valid;
            checking = null;
            if (!valid) {
                if (phase != 7) throw new Limit();
                missedFeedbackPoint();
                return;
            }
            if (++validation < original.size()) return;
        }
        if (phase == 7) {
            result = endpoint;
            done = true;
            budget.note("count_demand_projection", "verified; feedback point; variables=" + variables);
            return;
        }
        if (validation == original.size()) {
            result = counts; done = true;
            budget.note("count_demand_projection", "verified; variables=" + variables +
                    (repairingFeedback ? "; repaired feedback" : adjusting ? "; adjusted" :
                            "; projected=" + free.size() + "; rows=" + projectedRows) +
                    "; repairs=" + updates +
                    (sweep == null ? "" : "; rounds=" + sweep.rounds + "; jumps=" + sweep.jumps));
        }
    }

    // Ranking signal for a physically checked payment, never a bound.
    boolean mixedSurplus() { return mixedSurplus; }

    private int endpointCursor;
    private CheckRow checking;

    private final class CheckRow {
        private final BigInteger[] point;
        private final BigInteger upper;
        private final Iterator<Map.Entry<Integer, BigInteger>> terms;
        private BigInteger total = BigInteger.ZERO, smallest;
        private boolean shared, valid;

        CheckRow(ExactLinearProgram.Constraint row, BigInteger[] point) {
            this.point = point;
            upper = row.upper();
            terms = row.terms().entrySet().iterator();
        }

        boolean step() {
            while (terms.hasNext()) {
                hit();
                var term = terms.next();
                var x = point[term.getKey()];
                var unit = term.getValue();
                total = CountBounds.addProduct(total, unit, x);
                if (adjusting && !mixedSurplus && unit.signum() < 0 && x.signum() > 0) {
                    shared |= smallest != null;
                    smallest = smallest == null ? unit : smallest.max(unit);
                }
                if (terms.hasNext() && budget.yieldRequested()) return false;
            }
            mixedSurplus |= shared && total.compareTo(upper.add(smallest)) <= 0;
            valid = total.compareTo(upper) <= 0;
            return true;
        }
    }

    /**
     * Substitute the propagated endpoints, leaving the columns still on
     * [0, infinity) free. Test the origin of that projection directly.
     * Scatter only the fixed nonzeros through the column index, so a
     * large stocked subnetwork does not require replaying every edge.
     * The proposal is unguarded here: columns correspond to original.
     * Reuse the empty work queue mask to mark residuals stored in demand.
     * Untouched rows keep their original bounds.
     */
    private void checkResidualOrigin() {
        if (cursor < variables) {
            int v = cursor++;
            var x = feedback.preferred(v);
            endpoint[v] = x;
            if (x.signum() == 0) return;
            for (var edge : edges(v)) {
                hit();
                int r = edge.row();
                if (!queued.get(r)) {
                    demand[r] = original.get(r).upper();
                    queued.set(r);
                }
                demand[r] = demand[r].subtract(edge.coefficient().multiply(x));
            }
            return;
        }
        if (validation < original.size()) {
            int r = validation++;
            var rhs = queued.get(r) ? demand[r] : original.get(r).upper();
            if (rhs.signum() < 0) {
                queued.clear();
                missedFeedbackPoint();
                return;
            }
            if (validation < original.size()) return;
        }
        discardActivity();
        result = endpoint;
        done = true;
        budget.note("count_demand_projection", "verified; feedback residual origin; variables=" + variables
                + "; projected=" + (variables - boundColumns) + "; rows=" + original.size());
    }

    private void resumeProjection() {
        discardActivity();
        validation = 0;
        projectionRows = new ProjectionRows();
        phase = 1;
    }

    // When feedback jumps or stalls, the forced chain can be nearly paid
    // except for competing sources. Try the ordinary integer repair on the
    // lower corner before compiling a second representation of every row.
    // Do not freeze upper endpoints or feed any choice into the LP bounds.
    private boolean repairingFeedback;

    private void missedFeedbackPoint() {
        endpoint = null;
        cursor = validation = 0;
        discardActivity();
        if (!repairPivots) { resumeProjection(); return; }
        repairingFeedback = true;
        projectionBase = memory;
        phase = REPAIR_FEEDBACK;
    }

    private void repairFeedback() {
        try {
            hit();
            if (counts == null) {
                budget.note("count_demand_projection", "feedback repair");
                beginOriginalRepair(low);
            } else if (!queue.isEmpty()) repair(pop());
            else { orbit.close(); phase = 6; } // Recheck all original rows and side bounds.
        } catch (Limit ignored) {
            // A blocked payment is not a conflict, even for this proposal.
            leaveFeedbackRepair();
        }
    }

    private void leaveFeedbackRepair() {
        orbit.close();
        repairingFeedback = false;
        queue.clear(); queued.clear();
        counts = debts = null;
        canonical = supplier = null;
        gain = null; feedbackCost = null;
        mixed = false; updates = 0;
        budget.release(memory - projectionBase);
        memory = projectionBase;
        phase = RESUME_AFFINE;
    }

    // Collapse identical columns and duplicate obligations before choosing
    // the affine coordinates. All maps under construction are private here.
    private final class ProjectionRows {
        private final Map<Signature, Integer> signatures = new HashMap<>();
        private final BigInteger[] groupedLow = new BigInteger[variables];
        private final Map<ExactLinearProgram.RowKey, BigInteger> distinct = new LinkedHashMap<>();
        private int variable, row, edge, hash = 1;
        private record Signature(List<Edge> edges, int hash) {
            @Override public int hashCode() { return hash; }
        }
        private boolean aliases;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private ExactLinearProgram.RowBuilder builder;
        private BigInteger spacing;
        private Iterator<Map.Entry<ExactLinearProgram.RowKey, BigInteger>> remaining;

        ProjectionRows() {
            canonical = new int[variables];
            pivot = new int[variables];
            Arrays.fill(pivot, -1);
        }

        boolean step() {
            while (variable < variables) {
                var list = edges(variable);
                while (edge < list.size()) {
                    hit();
                    hash = 31 * hash + list.get(edge++).hashCode();
                    if (budget.yieldRequested()) return false;
                }
                hit();
                int v = variable++;
                Integer first = signatures.putIfAbsent(new Signature(list, hash), v);
                hash = 1;
                edge = 0;
                canonical[v] = first == null ? v : first;
                if (first == null) groupedLow[v] = low[v];
                else {
                    aliases = true;
                    groupedLow[first] = groupedLow[first].add(low[v]);
                }
                if (budget.yieldRequested()) return false;
            }
            while (row < proposal.size()) {
                var source = proposal.get(row);
                BigInteger upper = source.upper();
                if (terms == null) {
                    terms = source.indexingTerms();
                    if (aliases) builder = new ExactLinearProgram.RowBuilder();
                    spacing = repairPivots && upper.signum() > 0 ? BigInteger.ZERO : null;
                    if (!terms.hasNext()) hit();
                }
                while (terms.hasNext()) {
                    var term = terms.next();
                    hit();
                    int v = term.getKey();
                    // Identical columns always occur together with the same
                    // coefficient. Keep the first, preserving sorted order.
                    if (canonical[v] == v) {
                        if (aliases) builder.add(v, term.getValue());
                        if (spacing != null) {
                            spacing = spacing.gcd(term.getValue());
                            if (spacing.compareTo(upper) <= 0) spacing = null;
                        }
                    }
                    if (budget.yieldRequested()) return false;
                }
                if (spacing != null && spacing.signum() > 0) upper = BigInteger.ZERO;
                var shape = (aliases ? builder.build(upper) : source).key();
                BigInteger old = distinct.get(shape);
                if (old == null) {
                    reserve(192L + 80L * shape.terms().size());
                    distinct.put(shape, upper);
                } else if (upper.compareTo(old) < 0) distinct.put(shape, upper);
                terms = null;
                row++;
                if (budget.yieldRequested()) return false;
            }
            if (remaining == null) remaining = distinct.entrySet().iterator();
            while (remaining.hasNext()) {
                hit();
                var e = remaining.next();
                rows.add(new ExactLinearProgram.Constraint(e.getKey().terms(), e.getValue()));
                if (budget.yieldRequested()) return false;
            }
            projectionBase = memory;
            coordinates = new Coordinates(groupedLow);
            return true;
        }
    }

    private long neutralBytes() { return 256L + 164L * variables; }

    private final class Coordinates {
        private final BigInteger[] groupedLow;
        private final int[] produced;
        private final BitSet smallReserve = new BitSet();
        private int row, producer, v, dimension, added, restore, column;
        private boolean consumption, belowLot, decided, all, ready;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private CountPivotBlocks graph;

        Coordinates(BigInteger[] groupedLow) {
            this.groupedLow = groupedLow;
            produced = new int[variables];
            // A released pivot stays free. Only an as-yet untried stock
            // projection needs another scan of the original row shapes.
            if (groupedLow == null && (!repairPivots || stockPivoted)) ready = true;
        }

        boolean step() {
            if (!ready) {
                if (!select()) return false;
                ready = true;
            }
            if (freeIndex == null) {
                freeIndex = new int[variables];
                if (dependents == null) {
                    inCoupledBlock.clear();
                    equalities.clear();
                    nonnegative.clear();
                    graph = new CountPivotBlocks(pivot, rows, budget, equalities, inCoupledBlock, blocks);
                }
            }
            if (graph != null) {
                if (!graph.step()) return false;
                if (repairPivots) dependents = graph.dependents();
                graph = null;
            }
            while (column < variables) {
                hit();
                int id = column++;
                freeIndex[id] = -1;
                if (canonical[id] == id && pivot[id] < 0) {
                    freeIndex[id] = free.size();
                    free.add(id);
                    var expression = new LinkedHashMap<Integer, ExactRational>();
                    put(expression, id, ExactRational.ONE);
                    expressions.put(id, expression);
                }
                if (budget.yieldRequested()) return false;
            }
            return true;
        }

        private boolean select() {
            // A coordinate is eligible only when exactly one distinct
            // obligation produces it, and that row has no other supplier.
            // There can be no competing strength scores for such a pivot.
            while (row < rows.size()) {
                var source = rows.get(row);
                if (terms == null) {
                    producer = -1;
                    belowLot = true;
                    consumption = false;
                    terms = source.terms().entrySet().iterator();
                    if (!terms.hasNext()) hit();
                }
                while (terms.hasNext()) {
                    var term = terms.next();
                    hit();
                    int k = term.getKey();
                    if (term.getValue().signum() < 0) {
                        if (produced[k] != 0) sharedOutputs = true;
                        if (producer >= 0) produced[producer] = -1;
                        produced[k] = producer == -1 && produced[k] == 0 ? row + 1 : -1;
                        producer = producer == -1 ? k : -2;
                    } else if (term.getValue().signum() > 0) {
                        consumption = true;
                        if (term.getValue().compareTo(source.upper()) <= 0) belowLot = false;
                    }
                    if (budget.yieldRequested()) return false;
                }
                if (producer >= 0 && belowLot && consumption) smallReserve.set(producer);
                terms = null;
                row++;
            }
            while (v < variables) {
                int k = v++;
                int id = produced[k] - 1;
                if (groupedLow != null && id >= 0 &&
                        (groupedLow[k].signum() > 0 || rows.get(id).upper().signum() <= 0)) pivot[k] = id;
                if (canonical[k] == k && pivot[k] < 0) dimension++;
                budget.wordOperations(0, 1);
                if (budget.yieldRequested()) return false;
            }
            if (!decided) {
                long rectangle = CountNumericRelaxation.workspaceBytes(dimension, rows.size());
                if (!repairPivots || stockPivoted || dimension == 0 || rectangle <= neutralBytes()) return true;
                stockPivoted = true;
                // Price the tentative free coordinates without materializing
                // a full SCC graph and then immediately throwing it away.
                all = rectangle > Math.min(projectionBase, budget.availableBytes() - (long) TERM_BYTES * dimension);
                if (!budget.tryReserveSpare(neutralBytes())) return true;
                neutralMemory = neutralBytes();
                decided = true;
            }
            while (restore < variables) {
                int k = restore++;
                int id = produced[k] - 1;
                if (id >= 0 && pivot[k] < 0 && rows.get(id).upper().signum() > 0 &&
                        (all || smallReserve.get(k)) && !(roundingGuard && relaxedStock != null && relaxedStock.get(k))) {
                    var source = rows.get(id);
                    neutralRows.put(id, source);
                    rows.set(id, new ExactLinearProgram.Constraint(source.terms(), BigInteger.ZERO));
                    pivot[k] = id;
                    added++;
                }
                budget.wordOperations(0, 1);
                if (budget.yieldRequested()) return false;
            }
            budget.note("count_demand_stock_projection", "optional_neutral_pivots=" + added + "; previous_free=" + dimension);
            if (added == 0) {
                budget.release(neutralMemory);
                neutralMemory = 0;
            } else {
                if (!all || roundingGuard) useFixedStock = true;
                dependents = null;
                blocks.clear();
            }
            return true;
        }
    }

    private boolean positiveExpression(Map<Integer, ExactRational> source) {
        for (var coefficient : source.values()) {
            hit();
            if (coefficient.signum() < 0) return false;
        }
        return true;
    }

    // Retain exactly the expressions whose defining equations cannot
    // reach the released pivot. Their keys are variable ids, independent
    // of the new compact indices of the free variables. Every old SCC is
    // either discarded in full or reusable in full. Deleting a pivot can
    // split a discarded SCC but cannot merge two retained ones.
    private long retainIndependent(BitSet changed) {
        if (dependents == null) return 0;
        long scratch = 128L + 12L * variables;
        if (!budget.tryReserve(scratch)) return 0;
        try {
            var affected = (BitSet) changed.clone();
            int[] stack = new int[variables];
            int n = 0;
            for (int v = changed.nextSetBit(0); v >= 0; v = changed.nextSetBit(v + 1)) stack[n++] = v;
            while (n > 0) {
                hit();
                for (int v : dependents.get(stack[--n])) {
                    hit();
                    if (!affected.get(v)) {
                        stack[n++] = v;
                        affected.set(v);
                    }
                }
            }
            long held = 0;
            for (var it = expressions.entrySet().iterator(); it.hasNext();) {
                hit();
                var e = it.next();
                int v = e.getKey();
                if (affected.get(v) || pivot[v] < 0) it.remove();
                else held += (long) TERM_BYTES * e.getValue().size();
            }
            retained = expressions;
            expressions = new LinkedHashMap<>();
            return held;
        } finally {
            budget.release(scratch);
        }
    }

    private void releasePivot(int variable) {
        var changed = new BitSet(variables);
        changed.set(variable);
        releasePivots(changed, false);
    }

    private void releasePivots(BitSet changed, boolean rebuild) {
        // Tight material equalities are a candidate choice. Integer lower
        // bounds can select a row whose fractional equality fixes a producer
        // below zero. Keep that row as an inequality and free its producer;
        // the original integer rows still decide whether any candidate is valid.
        // Each retry removes a pivot.
        int first = changed.nextSetBit(0);
        budget.note("count_demand_repivot", "released_optional_equality; variable=" + first + "; row=" +
                pivot[first] + "; released=" + changed.cardinality());
        for (int v = first; v >= 0; v = changed.nextSetBit(v + 1)) {
            hit();
            // Restore the stock allowance together with the inequality.
            equalities.clear(pivot[v]);
            nonnegative.clear(v);
            var neutral = neutralRows.remove(pivot[v]);
            if (neutral != null) {
                rows.set(pivot[v], neutral);
                if (!roundingGuard && relaxedStock != null) relaxedStock.set(v);
            }
            pivot[v] = -1;
        }
        // A change of stock policy can also affect independent expressions.
        long held = rebuild ? 0 : retainIndependent(changed);
        // Removing singleton components can only delete edges in the
        // condensation DAG. The same topological order remains valid.
        // Old reverse edges can over-invalidate but cannot hide a change.
        // Removing a member of a coupled block may split it, so rebuild.
        if (dependents == null || changed.intersects(inCoupledBlock)) {
            dependents = null;
            blocks.clear();
        }
        numeric.close();
        free.clear(); expressions.clear(); projected.clear(); entries = 0; projectedRoots.clear();
        reduced = null; costs = null;
        freeIndex = null;
        // Keep the original charge for every retained coefficient.
        budget.release(memory - projectionBase - held);
        memory = projectionBase + held;
        block = cursor = 0;
        phase = 1;
        coordinates = new Coordinates(null);
    }

    private void eliminate(int[] block) {
        if (pivot[block[0]] < 0) return; // removed singleton
        // A singleton pivot is the only negative coefficient of its
        // row. With a nonpositive RHS its value is a nonnegative sum of
        // already constrained components and a nonnegative constant.
        // Do not use this induction inside a coupled block.
        if (block.length == 1 && rows.get(pivot[block[0]]).upper().signum() <= 0)
            nonnegative.set(block[0]);
        if (retained != null && retained.containsKey(block[0])) {
            for (int v : block) {
                hit();
                expressions.put(v, Objects.requireNonNull(retained.remove(v)));
            }
            return;
        }
        if (block.length == 1) {
            int v = block[0];
            var row = rows.get(pivot[v]);
            var value = new LinkedHashMap<Integer, ExactRational>();
            put(value, -1, ExactRational.of(row.upper()));
            for (var t : row.terms().entrySet()) {
                hit();
                if (t.getKey() != v)
                    add(value, expressions.get(t.getKey()), ExactRational.of(t.getValue().negate()));
            }
            // An optional zero-net pivot at a known, constant demand can
            // spend its own stock without introducing a new LP dimension.
            // This supplier has no other net product. The proposed minimum
            // is max(0, demand - stock) / yield. Original integer rows and
            // the physical schedule still decide acceptance.
            if (useFixedStock && value.size() == 1 && value.containsKey(-1)) {
                var originalRow = neutralRows.get(pivot[v]);
                if (originalRow != null) {
                    hit();
                    var negativeNeed = value.get(-1).add(ExactRational.of(originalRow.upper()));
                    if (negativeNeed.signum() >= 0) value.clear();
                    else value.put(-1, negativeNeed);
                }
            }
            divide(value, ExactRational.of(row.terms().get(v)));
            expressions.put(v, value);
            return;
        }
        coupled = new CoupledBlock(block);
    }

    /**
     * Only eliminate members of this SCC. In particular a sparse ring
     * needs no square workspace, and a boundary term must never replace
     * an internal pivot. Substitute the boundary expressions once while
     * reading the triangular system backwards.
     */
    private final class CoupledBlock implements AutoCloseable {
        private final int[] members;
        private final CountBalance matrix;
        private final Map<Integer, ExactRational.LinearSum> sums = new LinkedHashMap<>();
        private int index, scratch;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private CountBalance.Equation equation;
        private boolean triangular;

        CoupledBlock(int[] members) {
            this.members = members;
            var unknown = new BitSet(variables);
            for (int v : members) { hit(); unknown.set(v); }
            matrix = new CountBalance(variables, budget, unknown);
        }

        boolean step() {
            if (!triangular) {
                if (index < members.length) {
                    var source = rows.get(pivot[members[index]]);
                    if (terms == null) {
                        if (!matrix.begin(false, source.upper())) throw new Limit();
                        terms = source.terms().entrySet().iterator();
                    }
                    for (int i = 0; i < 32 && terms.hasNext(); i++) {
                        hit();
                        var t = terms.next();
                        if (!matrix.add(t.getKey(), t.getValue())) throw new Limit();
                    }
                    if (!terms.hasNext()) {
                        terms = null;
                        matrix.end();
                        index++;
                    }
                    return false;
                }
                if (!matrix.step(32)) return false;
                triangular = true;
                index = 0;
                return false;
            }
            if (equation == null) {
                equation = matrix.takeEquation();
                if (equation == null) throw new Limit();
                terms = equation.terms().entrySet().iterator();
                if (equation.rhs().signum() != 0) sum(-1).add(equation.rhs(), ExactRational.ONE);
            }
            if (terms.hasNext()) {
                var t = terms.next();
                if (t.getKey() == equation.subject()) return false;
                var known = expressions.get(t.getKey());
                if (known == null) throw new Limit();
                var multiplier = t.getValue().negate();
                for (var part : known.entrySet()) {
                    hit();
                    sum(part.getKey()).add(multiplier, part.getValue());
                }
                return false;
            }
            var result = new LinkedHashMap<Integer, ExactRational>();
            var divisor = equation.terms().get(equation.subject());
            for (var t : sums.entrySet()) {
                hit();
                put(result, t.getKey(), t.getValue().divide(divisor));
            }
            expressions.put(equation.subject(), result);
            equation = null;
            sums.clear();
            return ++index == members.length;
        }

        private ExactRational.LinearSum sum(int key) {
            var value = sums.get(key);
            if (value != null) return value;
            if (sums.size() >= scratch) {
                reserve(TERM_BYTES);
                scratch++;
            }
            sums.put(key, value = new ExactRational.LinearSum());
            return value;
        }

        @Override public void close() {
            matrix.close();
            long released = (long) scratch * TERM_BYTES;
            memory -= released;
            budget.release(released);
        }
    }

    private void project(ExactLinearProgram.Constraint row) {
        var value = new LinkedHashMap<Integer, ExactRational>();
        for (var t : row.terms().entrySet()) { hit(); add(value, expressions.get(t.getKey()), ExactRational.of(t.getValue())); }
        // A raw capacity can contradict a stock-preserving equality before
        // the later nonnegative-pivot check. Relax that optional equality,
        // rather than rejecting a physically funded use of existing stock.
        int constants = value.containsKey(-1) ? 1 : 0;
        if (value.size() == constants && value.getOrDefault(-1, ExactRational.ZERO)
                .compareTo(ExactRational.of(row.upper())) > 0 && releaseNeutral(row.terms().keySet())) return;
        constrain(value, row.upper());
    }

    private boolean releaseNeutral(Collection<Integer> roots) {
        if (neutralRows.isEmpty()) return false;
        long bytes = 256L + 40L * variables;
        if (!budget.tryReserve(bytes)) throw new Limit();
        int variable;
        try {
            var changed = new BitSet(variables);
            nearestNeutral(roots, new BitSet(variables), new ArrayDeque<>(), changed, true);
            variable = changed.nextSetBit(0);
        } finally { budget.release(bytes); }
        if (variable < 0) return false;
        budget.note("count_demand_stock_release", "variable=" + variable + "; row=" + pivot[variable]);
        releasePivot(variable);
        return true;
    }

    // Follow each conflicting branch only as far as its first optional
    // inventory assumption. A shared ancestor is released once. Continuing
    // past that boundary would make an entire chain free at the same time.
    private void nearestNeutral(Collection<Integer> roots, BitSet seen, ArrayDeque<Integer> pending,
                                BitSet changed, boolean first) {
        for (int root : roots) {
            hit();
            if (!seen.get(root)) { seen.set(root); pending.addLast(root); }
        }
        while (!pending.isEmpty()) {
            hit();
            int v = pending.removeFirst(), r = pivot[v];
            if (r < 0) continue;
            if (neutralRows.containsKey(r)) {
                changed.set(v);
                if (first) return;
                continue;
            }
            for (int k : rows.get(r).terms().keySet()) {
                hit();
                if (!seen.get(k)) { seen.set(k); pending.addLast(k); }
            }
        }
    }

    private boolean releaseNumericalAssumption(double[] dual) {
        if (dual == null || dual.length != reduced.size() || neutralRows.isEmpty()) return false;
        // Release the nearest optional assumptions on each nonzero ray
        // branch. Each pass removes pivots, never adds them back. The ray
        // directs the relaxation but cannot rule out any original solution.
        long bytes = 512L + 40L * variables;
        if (!budget.tryReserve(bytes)) throw new Limit();
        try {
            var changed = new BitSet(variables);
            var seen = new BitSet(variables);
            var pending = new ArrayDeque<Integer>();
            for (int i = 0; i < dual.length; i++) {
                hit();
                if (!Double.isFinite(dual[i]) || dual[i] == 0) continue;
                var roots = projectedRoots.get(reduced.get(i).key());
                if (roots != null) nearestNeutral(roots, seen, pending, changed, false);
            }
            if (changed.isEmpty()) return false;
            budget.note("count_demand_stock_release", "numerical; pivots=" + changed.cardinality());
            boolean rebuild = !useFixedStock;
            useFixedStock = true;
            releasePivots(changed, rebuild);
            return true;
        } finally { budget.release(bytes); }
    }

    private void constrain(Map<Integer, ExactRational> terms, BigInteger upper) {
        var constant = terms.remove(-1); var bound = ExactRational.of(upper);
        if (constant != null) bound = bound.subtract(constant);
        if (terms.isEmpty()) { if (bound.signum() < 0) throw new Limit(); return; }
        BigInteger denominator = bound.denominator();
        for (var v : terms.values()) { hit(); denominator = lcm(denominator, v.denominator()); }
        Map<Integer, BigInteger> integers = new LinkedHashMap<>(); BigInteger common = BigInteger.ZERO;
        for (var t : terms.entrySet()) {
            hit(); BigInteger a = scaled(t.getValue(), denominator); bounded(a);
            integers.put(freeIndex[t.getKey()], a);
            if (!common.equals(BigInteger.ONE)) common = CheckedAmounts.gcd(common, a);
        }
        BigInteger b = scaled(bound, denominator);
        if (common.signum() == 0) throw new Limit();
        BigInteger divisor = common;
        if (!divisor.equals(BigInteger.ONE)) {
            integers.replaceAll((k, v) -> CheckedAmounts.quotient(v, divisor));
            b = CheckedAmounts.floorDiv(b, common);
        }
        bounded(b);
        var shape = new ExactLinearProgram.RowKey(integers);
        BigInteger old = projected.get(shape);
        // Keep one immutable coefficient map for both the row index
        // and the LP, including when a tighter RHS replaces the row.
        if (old == null) shape = new ExactLinearProgram.Constraint(integers, b).key();
        if (!neutralRows.isEmpty() && (old == null || b.compareTo(old) < 0)) {
            Collection<Integer> roots = phase == 2 ? rows.get(cursor - 1).terms().keySet() : List.of(cursor - 1);
            reserve(128L + 32L * roots.size());
            projectedRoots.put(shape, List.copyOf(roots));
        }
        if (old == null) {
            reserve(128L + 192L * integers.size());
            entries += integers.size();
            projected.put(shape, b);
        }
        else if (b.compareTo(old) < 0) projected.put(shape, b);
        if (!denseFits() && !sparseFits()) throw new Limit();
    }

    private boolean denseFits() {
        return CountNumericRelaxation.fitsDense(free.size(), projected.size(), budget.memoryLimitBytes());
    }

    private boolean sparseFits() {
        return CountSparseRelaxation.canStart(free.size(), projected.size(), entries, budget.memoryLimitBytes());
    }

    private Objective objective;

    private final class Objective {
        private final Iterator<Map.Entry<ExactLinearProgram.RowKey, BigInteger>> constraints = projected.entrySet().iterator();
        private final Iterator<Map<Integer, ExactRational>> columns = expressions.values().iterator();
        private final Map<Integer, ExactRational> sum = new LinkedHashMap<>();
        private Iterator<Map.Entry<Integer, ExactRational>> terms;
        private Iterator<ExactRational> prices;
        private Iterator<Map.Entry<Integer, ExactRational>> scaling;
        private BigInteger denominator = BigInteger.ONE;

        boolean step() {
            if (reduced == null) reduced = new ArrayList<>(projected.size());
            while (constraints.hasNext()) {
                budget.wordOperations(0, 1);
                var e = constraints.next();
                reduced.add(new ExactLinearProgram.Constraint(e.getKey().terms(), e.getValue()));
                if (budget.yieldRequested()) return false;
            }
            while (terms != null || columns.hasNext()) {
                if (terms == null) terms = columns.next().entrySet().iterator();
                while (terms.hasNext()) {
                    hit();
                    var t = terms.next();
                    if (t.getKey() >= 0) {
                        var old = sum.get(t.getKey());
                        if (old == null) reserve(768);
                        sum.put(t.getKey(), (old == null ? ExactRational.ZERO : old).subtract(t.getValue()));
                    }
                    if (budget.yieldRequested()) return false;
                }
                terms = null;
            }
            if (prices == null) prices = sum.values().iterator();
            while (prices.hasNext()) {
                hit();
                denominator = lcm(denominator, prices.next().denominator());
                if (budget.yieldRequested()) return false;
            }
            if (scaling == null) {
                costs = new BigInteger[free.size()];
                Arrays.fill(costs, BigInteger.ZERO);
                scaling = sum.entrySet().iterator();
            }
            while (scaling.hasNext()) {
                hit();
                var t = scaling.next();
                int index = freeIndex[t.getKey()];
                costs[index] = scaled(t.getValue(), denominator);
                bounded(costs[index]);
                if (budget.yieldRequested()) return false;
            }
            budget.note("count_demand_projection", "compiled; variables=" + variables + "; projected=" + free.size() + "; rows=" + reduced.size());
            return true;
        }
    }

    private Restore restoring;

    // Keep the numerical point alive until every affine expression has been
    // evaluated exactly. A partially lifted point is never a repair seed.
    private final class Restore {
        private final double[] point;
        private final ExactRational[] values;
        private final BitSet rounded;
        private final Iterator<Map.Entry<Integer, Map<Integer, ExactRational>>> columns =
                expressions.entrySet().iterator();
        private Iterator<Map.Entry<Integer, ExactRational>> terms;
        private ExactRational sum;
        private int index, variable, floor;
        private boolean lifted;

        Restore(double[] point) {
            if (point.length != free.size()) throw new Limit();
            this.point = point;
            values = new ExactRational[point.length];
            rounded = !repairPivots || free.isEmpty() ? null : new BitSet(variables);
        }

        boolean step() {
            while (index < point.length) {
                hit();
                if (!Double.isFinite(point[index])) throw new Limit();
                var number = BigDecimal.valueOf(point[index]);
                int scale = number.scale();
                if (Math.abs(scale) > 256) throw new Limit();
                values[index++] = scale >= 0 ? new ExactRational(number.unscaledValue(), BigInteger.TEN.pow(scale)) :
                        ExactRational.of(number.unscaledValue().multiply(BigInteger.TEN.pow(-scale)));
                if (budget.yieldRequested()) return false;
            }
            if (!lifted) {
                if (counts == null) {
                    counts = new BigInteger[variables];
                    Arrays.fill(counts, BigInteger.ZERO);
                }
                while (terms != null || columns.hasNext()) {
                    if (terms == null) {
                        var entry = columns.next();
                        variable = entry.getKey();
                        terms = entry.getValue().entrySet().iterator();
                        sum = ExactRational.ZERO;
                    }
                    while (terms.hasNext()) {
                        hit();
                        var t = terms.next();
                        sum = sum.add(t.getKey() < 0 ? t.getValue() : t.getValue().multiply(values[freeIndex[t.getKey()]]));
                        if (budget.yieldRequested()) return false;
                    }
                    hit();
                    int v = variable;
                    var proposed = sum.signum() <= 0 ? BigInteger.ZERO : sum.ceil();
                    if (rounded != null && !sum.denominator().equals(BigInteger.ONE) &&
                            proposed.compareTo(low[v]) > 0 && (high[v] == null || proposed.compareTo(high[v]) <= 0))
                        rounded.set(v);
                    // Clip a numerical proposal only. Original rows are still checked.
                    proposed = proposed.max(low[v]);
                    if (high[v] != null) proposed = proposed.min(high[v]);
                    counts[v] = proposed;
                    bounded(proposed);
                    terms = null;
                    if (budget.yieldRequested()) return false;
                }
                releaseProjection();
                lifted = true;
                long bytes = 64L + 208L * variables;
                if (rounded != null && !rounded.isEmpty() && budget.tryReserve(bytes)) {
                    memory += bytes;
                    floorSeed = counts.clone();
                }
            }
            if (floorSeed != null) {
                while ((floor = rounded.nextSetBit(floor)) >= 0) {
                    hit();
                    floorSeed[floor] = counts[floor].subtract(BigInteger.ONE);
                    floor++;
                    if (budget.yieldRequested()) return false;
                }
            }
            long bytes = 64L + 208L * variables;
            if (!roundingGuard && budget.tryReserveSpare(bytes)) {
                roundingSeedMemory = bytes;
                roundingSeed = counts.clone();
            }
            return true;
        }
    }

    private void releaseProjection() {
        // Materialization is complete. Neither repair needs the rational
        // expressions, the equality transform, or a second LP solve.
        projectedRows = reduced.size();
        reduced = null;
        costs = null;
        expressions.clear();
        projected.clear(); entries = 0;
        projectedRoots.clear();
        dependents = null;
        freeIndex = null;
        budget.release(memory - projectionBase);
        memory = projectionBase;
    }

    /** Try an increment to a previously checked point after a goal changes.
     * No old bound, balance, row price or activation is assumed valid. */
    CountDemandProjection repairFrom(BigInteger[] seed) {
        if (done) return this;
        if (setup == null || adjusting || seed.length != variables) throw new IllegalArgumentException("Invalid repair origin");
        adjusting = true;
        setup.seed = seed.clone();
        return this;
    }

    private void beginOriginalRepair(BigInteger[] seed) {
        counts = adjusting ? seed : seed.clone();
        canonical = new int[variables];
        beginRepair();
        repairIndex.column = 0;
    }

    /** Once the first corner passes physical checks, its owner may
     * also ask for a cheaper bill. The first plan stays with the owner. */
    boolean compareFloor() {
        if (result == null || comparing) return false;
        if (repairingFeedback) {
            // The owner has retained this corner as a physical plan. The
            // affine alternative can still improve a non-empty supply bill.
            leaveFeedbackRepair();
        } else {
            if (floorSeed == null) return false;
            phase = 8;
        }
        result = null;
        done = false;
        comparing = true;
        return true;
    }

    private void restoreFloor() {
        // The rows and canonical producers do not change with the seed.
        if (tail != null) tail.rewind();
        counts = floorSeed;
        floorSeed = null;
        repairOrder = null;
        feedbackCost = null;
        sweep = null;
        sweepTried = false;
        beginRepair();
    }

    private void beginRepair() {
        orbit.close();
        debts = new BigInteger[original.size()]; queue.clear(); queued.clear();
        long indexBytes = 64L + 12L * original.size();
        if (phase == REPAIR_FEEDBACK) {
            if (!budget.tryReserveSpare(indexBytes)) throw new Limit();
            memory += indexBytes;
        } else reserve(indexBytes);
        supplier = new int[original.size()];
        gain = new double[original.size()];
        repairIndex = new RepairIndex();
    }

    private RepairIndex repairIndex;
    private final class RepairIndex {
        int column = variables, row, producer;
        private double largest;
        private BigInteger debt;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;

        boolean step() {
            while (column < variables) {
                hit();
                if (counts[column].signum() < 0) throw new Limit();
                bounded(counts[column]);
                canonical[column] = column;
                column++;
                if (budget.yieldRequested()) return false;
            }
            while (row < original.size()) {
                if (terms == null) {
                    var constraint = original.get(row);
                    debt = constraint.upper().negate();
                    producer = -1;
                    largest = 1;
                    terms = constraint.terms().entrySet().iterator();
                    if (!terms.hasNext()) hit();
                }
                while (terms.hasNext()) {
                    var t = terms.next();
                    hit();
                    int v = t.getKey();
                    var a = t.getValue();
                    debt = CountBounds.addProduct(debt, a, counts[v]);
                    if (a.signum() < 0) {
                        if (canonical[v] == v) producer = producer == -1 ? v : -2;
                        largest = Math.max(largest, -a.doubleValue());
                    }
                    if (budget.yieldRequested()) return false;
                }
                supplier[row] = producer;
                mixed |= producer == -2;
                gain[row] = largest;
                debts[row] = debt;
                if (debt.signum() > 0) enqueue(row);
                row++;
                terms = null;
                if (budget.yieldRequested()) return false;
            }
            orderRepairs();
            return true;
        }
    }

    private void orderRepairs() {
        if (!queue.isEmpty() && mixed) {
            long bytes = 256L + 12L * original.size();
            if (phase == REPAIR_FEEDBACK ? budget.tryReserveSpare(bytes) : budget.tryReserve(bytes)) {
                memory += bytes;
                feedbackCost = new CountRepairFeedback(original, supplier, debts, this::hit);
            }
        }
        if (!queue.isEmpty() && sharedOutputs && !free.isEmpty() && stalled()) repairOrder = new RepairOrder();
    }

    /**
     * A multi-output source can pay a second demand before it reaches
     * the alternatives queue. Accumulate the forced demands in SCC order,
     * then serve the free and shared suppliers. Defer earlier components
     * to the next pass so a tight feedback loop cannot starve other rows.
     */
    private final class RepairOrder {
        final int[] position, rowAt;
        int cursor;

        RepairOrder() {
            int n = original.size();
            reserve(256L + 8L * (variables + n + 2));
            position = new int[n];
            rowAt = new int[n];
            int[] rank = new int[variables];
            Arrays.fill(rank, blocks.size());
            int[] starts = new int[blocks.size() + 2];
            int group = 0;
            for (var component : blocks) {
                for (int v : component) { hit(); if (pivot[v] >= 0) rank[v] = group; }
                group++;
            }
            for (int r = 0; r < n; r++) {
                hit();
                position[r] = supplier[r] < 0 ? group + 1 : rank[supplier[r]];
                starts[position[r]]++;
            }
            int offset = 0;
            for (int i = 0; i < starts.length; i++) {
                hit();
                int count = starts[i];
                starts[i] = offset;
                offset += count;
            }
            for (int r = 0; r < n; r++) {
                hit();
                position[r] = starts[position[r]]++;
                rowAt[position[r]] = r;
            }
            queued.clear();
            while (!queue.isEmpty()) { hit(); queued.set(position[queue.removeFirst()]); }
        }

        int next() {
            int index = queued.nextSetBit(cursor);
            if (index < 0) index = queued.nextSetBit(0);
            queued.clear(index);
            cursor = index + 1;
            return rowAt[index];
        }
    }

    private CountTailOrder tail;
    private boolean tailTried;

    private boolean defer(int row) { return tail != null && tail.deferred(supplier[row]); }

    private RepairOrder repairOrder;
    private ForcedSweep sweep;
    private boolean sweepTried, adjusting, mixed, mixedSurplus;
    private CountRepairFeedback feedbackCost;

    /**
     * A closed block may need many rounds of unit repairs. With one
     * supplier per row, positive debt forces that supplier to increase.
     * Raise each such variable once, recording the debt just before its
     * move. A second identical sequence is forced while each recorded
     * debt stays positive. Across k repeats that debt is
     *
     *     recorded + k * (end - start)
     *
     * so the earliest zero gives an exact stopping point. This holds
     * for partial rounds too. Only the actual change is used to skip;
     * the full-round estimate below only orders the queue. All changes
     * belong to this rounded candidate, never to global lower bounds.
     */
    private final class ForcedSweep {
        int rounds, jumps;
        final BigInteger[] start = new BigInteger[debts.length];
        final BigInteger[] recorded = new BigInteger[debts.length];
        final BigInteger[] loss = new BigInteger[debts.length];
        final BigInteger[] priority = new BigInteger[debts.length];
        final BitSet moved = new BitSet(variables);
        final TreeSet<Integer> ready = new TreeSet<>(Comparator
                .<Integer, BigInteger>comparing(i -> priority[i], Comparator.nullsFirst(Comparator.reverseOrder()))
                .thenComparingInt(Integer::intValue));

        ForcedSweep() {
            queue.clear();
            queued.clear();
            for (int r = 0; r < debts.length; r++) {
                hit();
                if (supplier[r] == -2) throw new Limit();
                var delta = BigInteger.ZERO;
                for (var t : original.get(r).terms().entrySet()) {
                    hit();
                    int v = t.getKey();
                    if (canonical[v] == v) delta = delta.subtract(t.getValue());
                }
                loss[r] = delta;
                start[r] = debts[r];
                offer(r);
            }
        }

        private void offer(int r) {
            if (debts[r].signum() <= 0) return;
            if (supplier[r] < 0) throw new Limit();
            if (moved.get(supplier[r])) return;
            // A row losing no debt in a full round can lead indefinitely.
            // Prefer generous margins so later rows collect more demand.
            priority[r] = loss[r].signum() <= 0 ? null :
                    debts[r].subtract(BigInteger.ONE).divide(loss[r]);
            ready.add(r);
        }

        boolean step() {
            if (!ready.isEmpty()) {
                int r = ready.pollFirst(), v = supplier[r];
                if (moved.get(v)) return false;
                moved.set(v);
                recorded[r] = debts[r];
                for (var edge : edges(v)) {
                    hit();
                    int i = edge.row();
                    if (debts[i].signum() > 0) ready.remove(i);
                    debts[i] = debts[i].add(edge.coefficient());
                    offer(i);
                }
                return false;
            }
            if (moved.isEmpty()) return true;
            BigInteger extra = null;
            for (int i = 0; i < debts.length; i++) {
                hit();
                if (recorded[i] == null) continue;
                if (start[i].compareTo(debts[i]) > 0) {
                    var bound = recorded[i].subtract(BigInteger.ONE).divide(start[i].subtract(debts[i]));
                    extra = extra == null ? bound : extra.min(bound);
                }
                recorded[i] = null;
            }
            // An indefinitely repeatable forced sequence has no finite
            // completion above this point. Decline only this proposal.
            if (extra == null) throw new Limit();
            rounds++;
            if (extra.signum() > 0) jumps++;
            var stride = extra.add(BigInteger.ONE);
            for (int v = moved.nextSetBit(0); v >= 0; v = moved.nextSetBit(v + 1)) {
                hit();
                counts[v] = counts[v].add(stride);
                bounded(counts[v]);
                if (!roundingGuard && high[v] != null && counts[v].compareTo(high[v]) > 0) throw new Limit();
            }
            moved.clear();
            for (int i = 0; i < debts.length; i++) {
                hit();
                if (extra.signum() != 0 && debts[i] != start[i])
                    debts[i] = CountBounds.addProduct(debts[i], debts[i].subtract(start[i]), extra);
                start[i] = debts[i];
                offer(i);
            }
            return ready.isEmpty();
        }
    }

    private void repair(int row) {
        if (debts[row].signum() <= 0) return;
        updates++;
        if (orbit.repeats(row, debts, queue, queued)) throw new Limit();
        int best = -1, bestDebts = Integer.MAX_VALUE; double bestWeight = Double.POSITIVE_INFINITY;
        BigInteger runs = null;
        boolean bestReturns = false;
        if (supplier[row] >= 0) {
            hit();
            best = supplier[row];
            runs = CheckedAmounts.ceilDiv(debts[row], original.get(row).terms().get(best).negate());
        } else for (var source : original.get(row).terms().entrySet()) {
            hit();
            int v = source.getKey();
            if (source.getValue().signum() >= 0 || canonical[v] != v) continue;
            var output = source.getValue().negate();
            var extra = CheckedAmounts.ceilDiv(debts[row], output);
            int negative = 0;
            double weight = 0;
            boolean cyclicLoss = false;
            for (var e : edges(v)) {
                hit();
                BigInteger after = CountBounds.addProduct(debts[e.row()], e.coefficient(), extra);
                if (after.signum() <= 0) continue;
                orbit.read(e.row());
                if (++negative > bestDebts && !bestReturns) break;
                if (!cyclicLoss && feedbackCost != null && e.coefficient().signum() > 0)
                    cyclicLoss = feedbackCost.directLoss(row, output, e.row(), e.coefficient());
                weight += after.doubleValue() / gain[e.row()];
            }
            if (negative > bestDebts && !bestReturns) continue;
            if (!cyclicLoss && feedbackCost != null) cyclicLoss = feedbackCost.pathLoss(row, v, output, orbit);
            boolean cheaper = negative < bestDebts || negative == bestDebts &&
                    (weight < bestWeight || weight == bestWeight && (runs == null || extra.compareTo(runs) < 0));
            if (best < 0 || (bestReturns != cyclicLoss ? bestReturns : cheaper)) {
                best = v; runs = extra; bestDebts = negative; bestWeight = weight; bestReturns = cyclicLoss;
            }
        }
        if (best < 0) {
            if (floorSeed == null || supplier[row] != -1) throw new Limit();
            // Only increases are possible on this path. A row without
            // a producer cannot be repaired by any more increases. Keep
            // the same LP basis, restart from its other integer corner,
            // and let the ordinary repair restore actual batch demands.
            budget.note("count_demand_rounding", "retry_floor; exhausted_material_row=" + row);
            phase = 8;
            return;
        }
        counts[best] = counts[best].add(runs); bounded(counts[best]);
        for (var e : edges(best)) {
            hit(); debts[e.row()] = CountBounds.addProduct(debts[e.row()], e.coefficient(), runs);
            if (debts[e.row()].signum() > 0) {
                if (feedbackCost != null && e.coefficient().signum() > 0) feedbackCost.raised(e.row(), row, updates);
                if (!defer(e.row())) enqueue(e.row());
            }
        }
    }

    private void add(Map<Integer, ExactRational> target, Map<Integer, ExactRational> source, ExactRational factor) {
        if (source == null) throw new Limit();
        for (var t : source.entrySet()) { hit(); put(target, t.getKey(), target.getOrDefault(t.getKey(), ExactRational.ZERO).add(t.getValue().multiply(factor))); }
    }
    private void put(Map<Integer, ExactRational> target, int key, ExactRational value) {
        if (value.signum() == 0) { target.remove(key); return; }
        if (!target.containsKey(key)) reserve(TERM_BYTES);
        target.put(key, value);
    }
    private void divide(Map<Integer, ExactRational> row, ExactRational divisor) {
        for (var t : row.entrySet()) { hit(); t.setValue(t.getValue().divide(divisor)); }
    }
    private static BigInteger scaled(ExactRational value, BigInteger denominator) {
        var d = value.denominator();
        if (d.equals(denominator)) return value.numerator();
        var factor = CheckedAmounts.quotient(denominator, d);
        return value.numerator().equals(BigInteger.ONE) ? factor : value.numerator().multiply(factor);
    }

    private static BigInteger lcm(BigInteger a, BigInteger b) {
        BigInteger next;
        if (a.equals(b) || b.equals(BigInteger.ONE)) next = a;
        else if (a.equals(BigInteger.ONE)) next = b;
        else {
            var gcd = CheckedAmounts.gcd(a, b);
            next = gcd.equals(b) ? a : gcd.equals(a) ? b : CheckedAmounts.quotient(a, gcd).multiply(b);
        }
        bounded(next); return next;
    }
    private static void bounded(BigInteger value) { if (value.bitLength() > 1024) throw new Limit(); }
    private void enqueue(int row) {
        if (repairOrder != null) queued.set(repairOrder.position[row]);
        else if (!queued.get(row)) { queued.set(row); queue.addLast(row); }
    }
    private int pop() { int row = queue.removeFirst(); queued.clear(row); return row; }
    private void hit() {
        budget.charge(1);
    }
    private void reserve(long bytes) { if (!budget.tryReserve(bytes)) throw new Limit(); memory += bytes; }
    BigInteger[] result() { return result; }
    long work() { return work; }

    private boolean retryRounding() {
        // Keep every previously successful candidate unchanged. Only a failed
        // integer restoration may try this interior point, once, with the
        // same account. Failure of the stricter rows proves nothing about the
        // original model; both repair and final validation still use original.
        if (adjusting || roundingGuard || roundingRetry != null || counts == null || phase < 5) return false;
        try {
            var active = new BitSet(variables);
            for (int v = 0; v < variables; v++) {
                hit(); if (counts[v].signum() > 0) active.set(v);
            }
            if (active.isEmpty()) return false;
            clearWorkspace();
            budget.note("count_demand_rounding", "retry_with_consumer_slack; active=" + active.cardinality());
            roundingRetry = new CountDemandProjection(variables, original, budget, repairPivots, active);
            roundingRetry.relaxedStock = relaxedStock;
            relaxedStock = null;
            return true;
        } catch (Limit | ExactRational.PrecisionLimit ignored) { return false; }
    }

    private void clearWorkspace() {
        orbit.close();
        if (coupled != null) { coupled.close(); coupled = null; }
        numeric.close(); budget.release(memory); memory = 0;
        repairIndex = null;
        propagation.terms = null;
        propagation.variable = -1;
        restoring = null;
        checking = null;
        endpointCursor = 0;
        objective = null;
        setup = null; projectionRows = null; coordinates = null; columns = null;
        rows.clear(); blocks.clear(); queue.clear(); expressions.clear(); projected.clear(); entries = 0; projectedRoots.clear();
        retained = null;
        dependents = null;
        inCoupledBlock.clear();
        neutralRows.clear(); budget.release(neutralMemory); neutralMemory = 0;
        free.clear(); reduced = null; costs = null; canonical = pivot = freeIndex = null;
        feedback = null;
        repairingFeedback = false;
        tail = null;
        repairOrder = null;
        feedbackCost = null;
        sweep = null;
        demand = null;
        supplier = cause = null;
        activityBytes = 0;
        gain = null;
        floorSeed = null;
        low = high = debts = endpoint = counts = null; proposal = original;
    }

    @Override public void close() {
        if (roundingRetry != null) roundingRetry.close(); roundingRetry = null;
        if (residual != null) residual.close(); residual = null;
        budget.release(roundingSeedMemory); roundingSeedMemory = 0; roundingSeed = null;
        clearWorkspace(); done = true;
    }
}
