// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigDecimal;
import java.math.BigInteger;
import java.math.MathContext;
import java.math.RoundingMode;
import java.util.*;

/** Exact, globally valid row explanations suggested by a bounded numerical relaxation. */
final class CountLpLearning {
    record Cut(ExactLinearProgram.Constraint row, Map<Integer, BigInteger> parents, BigInteger divisor) {
        Cut {
            // Parent order affects bounded template reconstruction and its
            // charged intermediate arithmetic. It must not depend on a JVM's
            // Map.copyOf iteration salt or a caller mutating the proposal.
            parents = Collections.unmodifiableMap(new TreeMap<>(parents));
        }
    }

    /** Retain numerical state and original-row structure; cuts still cite original global rows. */
    static final class Session implements AutoCloseable {

        private CountNumericRelaxation.Session numerical;
        private CountNumericRelaxation.Projection sparse;
        private CountLpStructure structure;
        private PlanningBudget budget;
        private long prepared, structureHits;
        private final boolean integerDomains;
        private Projection projection, input;
        private CountLpProjection.Size sizing;
        private CountLpProjection.Build building;
        private long projectionMemory, liftMemory;
        private CountNumericRelaxation.Result ready;
        private Lift lifting;

        Session(boolean integerDomains) {
            this.integerDomains = integerDomains;
            numerical = new CountNumericRelaxation.Session();
        }

        Result solve(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                     PlanningBudget budget) {
            if (this.budget != budget) {
                numerical.close();
                clearProjection();
                clearStructure();
                numerical = new CountNumericRelaxation.Session();
                this.budget = budget;
            }
            try {
                budget.checkpoint();
                if (lower.length < 2 || upper.length != lower.length) {
                    numerical.close();
                    clearProjection();
                    return null;
                }
                var helper = new CountLpLearning(budget, integerDomains);
                if (pending()) {
                    var active = input != null ? input : projection;
                    if (active.matches(rows, lower, upper, budget)) return resume();
                    // Even if preparation of the new model fails, no old cold
                    // state may keep its owner waiting for a different scope.
                    numerical.close();
                    clearProjection();
                }
                if (!integerDomains) {
                    if (structure != null && structure.matches(rows, lower.length)) structureHits++;
                    else {
                        clearStructure();
                        structure = CountLpStructure.create(rows, lower.length, budget, () -> budget.charge(1));
                        if (structure != null) prepared++;
                    }
                } else clearStructure();
                // Freeze the source *before* the first partial coefficient.
                // Mutating the caller's box must invalidate even a size scan.
                if (!reserveProjection(CountLpProjection.bytes(rows.size(), lower.length, 0))) return null;
                input = new Projection(List.copyOf(rows), lower.clone(), upper.clone(), null);
                sizing = new CountLpProjection.Size(input.rows(), lower.length);
                var result = prepare(helper);
                if (!pending()) clearProjection();
                return result;
            } catch (RuntimeException | Error failure) {
                numerical.close();
                clearProjection();
                clearStructure();
                throw failure;
            }
        }

        /** Continue the immutable projected problem, without rescanning caller-owned arrays.
         * Clients with mutable inputs must use solve() to check for a changed problem. */
        Result resume() {
            if (!pending()) throw new IllegalStateException("No suspended LP");
            try {
                budget.checkpoint();
                var helper = new CountLpLearning(budget, integerDomains);
                return input != null ? prepare(helper) : helper.solveProjected(projection, this);
            } catch (RuntimeException | Error failure) {
                numerical.close();
                clearProjection();
                clearStructure();
                throw failure;
            } finally {
                if (!pending()) clearProjection();
            }
        }

        private boolean reserveProjection(long bytes) {
            if (bytes == Long.MAX_VALUE) return false;
            if (grow(bytes)) return true;
            if (structure == null) return false;
            clearStructure();
            return grow(bytes);
        }

        private Result prepare(CountLpLearning helper) {
            if (building == null) {
                if (structure == null && !sizing.step(budget, true)) return null;
                long bytes = structure == null ? sizing.bytes() :
                        CountLpProjection.bytes(input.rows(), input.low().length, structure, budget);
                if (!reserveProjection(bytes)) {
                    clearProjection();
                    return null;
                }
                building = new CountLpProjection.Build(input.rows(), input.low(), input.high(),
                        integerDomains, structure, budget);
                sizing = null;
            }
            if (!building.step(true)) return null;
            var matrix = building.result();
            var frozen = input;
            building = null;
            input = null;
            if (matrix == null) return null;
            return helper.solveProjected(new Projection(frozen.rows(), frozen.low(), frozen.high(), matrix), this);
        }

        boolean pending() { return input != null || numerical.pending() || sparse != null || ready != null || lifting != null; }

        private CountNumericRelaxation.Result advance(CountLpProjection p) {
            var rows = p.reduced();
            var cost = p.cost();
            if (sparse == null && !numerical.pending() &&
                    CountNumericRelaxation.preferSparse(cost.length, rows.size(), p.entries(), budget)) {
                numerical.close();
                sparse = new CountNumericRelaxation.Projection(budget, false);
            }
            if (sparse == null)
                return numerical.pending() ? numerical.resume() : numerical.begin(rows, cost, budget, null);
            var result = sparse.solve(rows, cost, p.entries());
            if (!sparse.pending()) {
                sparse.close();
                sparse = null;
            }
            return result;
        }

        private boolean grow(long bytes) {
            if (bytes <= projectionMemory) return true;
            if (!budget.tryReserveAfterCache(bytes - projectionMemory)) return false;
            projectionMemory = bytes;
            return true;
        }

        private void retainProjection(Projection next, CountNumericRelaxation.Result proposal) {
            if (projection == null) {
                // A retained dense basis has paid for its immutable rows.
                // Both sparse and workspace-only dense continuations borrow
                // this owner's matrix and keep its original reservation.
                // Keep the inverse, references to each source row and both
                // endpoint arrays. A paused solve never needs to reserve more
                // space for lifting than an uninterrupted solve.
                long bytes = 4096L + 192L * next.low().length + 128L * next.rows().size();
                liftMemory = Math.min(projectionMemory, 4096L + 1024L * next.low().length + 640L * next.rows().size());
                projection = proposal == null ? next : next.withoutMatrix();
                if (sparse == null && !numerical.borrowing() && projectionMemory > bytes) {
                    budget.release(projectionMemory - bytes);
                    projectionMemory = bytes;
                }
            } else if (proposal != null && ready == null) {
                projection = projection.withoutMatrix();
            }
            ready = proposal;
        }

        private void clearProjection() {
            if (sparse != null) sparse.close();
            sparse = null;
            input = projection = null;
            sizing = null;
            building = null;
            ready = null;
            lifting = null;
            if (budget != null) budget.release(projectionMemory);
            projectionMemory = liftMemory = 0;
        }

        private void clearStructure() {
            if (structure != null) structure.close();
            structure = null;
        }

        long reused() {
            return numerical.reused();
        }

        long rebuilt() {
            return numerical.rebuilt();
        }

        long invalidated() {
            return numerical.invalidated();
        }

        long fallbacks() {
            return numerical.fallbacks();
        }

        @Override
        public void close() {
            numerical.close();
            clearProjection();
            clearStructure();
            if (budget != null) budget.note("count_lp_basis", "reused=" + reused() + "; rebuilt=" + rebuilt() +
                    "; invalidated=" + invalidated() + "; restored=" + numerical.restored() + "; fallbacks=" + fallbacks() +
                    "; cold_resumes=" + numerical.resumed() + "; warm_resumes=" + numerical.warmResumed());
            if (budget != null) budget.note("count_lp_structure", "prepared=" + prepared + "; hits=" + structureHits);
            budget = null;
        }
    }

    private record Projection(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                              CountLpProjection matrix) {
        Projection withoutMatrix() {
            return new Projection(rows, low, high, matrix.withoutMatrix());
        }

        boolean matches(List<ExactLinearProgram.Constraint> next, BigInteger[] lower, BigInteger[] upper,
                        PlanningBudget budget) {
            if (!CountLpMatch.sources(rows, next, budget) || lower.length != low.length || upper.length != high.length) return false;
            for (int i = 0; i < low.length; i++) {
                budget.cacheScan();
                if (!Objects.equals(low[i], lower[i]) || !Objects.equals(high[i], upper[i])) return false;
            }
            return true;
        }
    }

    static final class Result implements AutoCloseable {

        final double[] point;
        final Cut cut;
        final boolean numericalInfeasible;
        final long numericalWork;
        final BigInteger[] integerPoint;
        private final PlanningBudget budget;
        private long memory;

        Result(double[] point, Cut cut, boolean numericalInfeasible, long numericalWork, PlanningBudget budget, long memory) {
            this(point, cut, numericalInfeasible, numericalWork, budget, memory, null);
        }

        Result(double[] point, Cut cut, boolean numericalInfeasible, long numericalWork, PlanningBudget budget, long memory,
               BigInteger[] integerPoint) {
            this.point = point;
            this.cut = cut;
            this.numericalInfeasible = numericalInfeasible;
            this.numericalWork = numericalWork;
            this.budget = budget;
            this.memory = memory;
            this.integerPoint = integerPoint;
        }

        @Override
        public void close() {
            budget.release(memory);
            memory = 0;
        }
    }

    private final PlanningBudget budget;
    private final boolean integerDomains;

    private CountLpLearning(PlanningBudget budget, boolean integerDomains) {
        this.budget = budget;
        this.integerDomains = integerDomains;
    }

    /** Projection, suspended tableau and exact lifting are successive uses of
     * the same paid workspace. A pause never requires a second full admission. */
    private Result solveProjected(Projection projection, Session owner) {
        if (owner.lifting != null) return owner.lifting.advance(owner);
        var numerical = owner.ready;
        if (numerical == null) {
            numerical = owner.advance(projection.matrix());
            if (numerical == null) {
                if (owner.pending()) owner.retainProjection(projection, null);
                return null;
            }
            if (budget.yieldRequested()) {
                owner.retainProjection(projection, numerical);
                return null;
            }
        }
        owner.ready = null;
        if (owner.projection != null && !owner.grow(owner.liftMemory)) return null;
        if (owner.projection == null) owner.projection = projection.withoutMatrix();
        owner.lifting = new Lift(owner.projection, numerical);
        return owner.lifting.advance(owner);
    }

    /** The numerical result remains private until all parents and coefficients
     * of the proposed cut have been reconstructed in original coordinates. */
    private final class Lift {
        private final Projection problem;
        private final CountNumericRelaxation.Result proposal;
        private final List<Integer> source;
        private final int objective;
        private final double[] point;
        private BigInteger[] integerPoint;
        private int variable, dual, row, precision;
        private double maximum, minimum = Double.POSITIVE_INFINITY;
        private int[] scales;
        private final Map<Integer, long[]> fractions = new TreeMap<>();
        private Iterator<Map.Entry<Integer, long[]>> rational;
        private BigInteger denominator = BigInteger.ONE;
        private final Map<Integer, BigInteger> weights = new TreeMap<>();
        private Combination combination;

        Lift(Projection problem, CountNumericRelaxation.Result proposal) {
            this.problem = problem;
            this.proposal = proposal;
            source = problem.matrix().source();
            objective = proposal.phaseOneInfeasible() ? -1 : problem.matrix().objective();
            maximum = proposal.phaseOneInfeasible() ? 0 : 1;
            point = proposal.point() == null ? null : new double[problem.low().length];
            if (point != null && integerDomains) integerPoint = new BigInteger[point.length];
        }

        Result advance(Session owner) {
            while (point != null && variable < point.length) {
                budget.charge(1);
                int i = variable++, column = problem.matrix().map()[i];
                var low = problem.low()[i];
                double offset = column < 0 ? 0 : proposal.point()[column];
                point[i] = low.doubleValue() + offset;
                if (integerPoint != null) {
                    if (column < 0) integerPoint[i] = low;
                    else if (!Double.isFinite(offset)) integerPoint = null;
                    else {
                        // Round before adding an exact offset above 2^53.
                        var rounded = BigDecimal.valueOf(offset).setScale(0, RoundingMode.HALF_EVEN).toBigIntegerExact();
                        integerPoint[i] = add(low, rounded);
                    }
                }
                if (budget.workerYieldRequested()) return null;
            }
            while (dual < source.size()) {
                budget.charge(1);
                double value = proposal.dual()[dual++];
                if (value > 0 && Double.isFinite(value)) {
                    maximum = Math.max(maximum, value);
                    minimum = Math.min(minimum, value);
                }
                if (budget.workerYieldRequested()) return null;
            }
            if (scales == null) {
                if (objective >= 0) minimum = Math.min(minimum, 1);
                int span = Double.isFinite(minimum) ? Math.max(0, Math.getExponent(maximum) - Math.getExponent(minimum)) : 0;
                int last = Math.min(512, 30 + span);
                // Zero denotes the rational proposal, followed by binary scales.
                scales = maximum <= 0 ? new int[]{0} : last > 30 ? new int[]{0, 10, 20, 30, last} : new int[]{0, 10, 20, 30};
            }
            Cut cut = null;
            while (precision < scales.length) {
                if (combination == null) {
                    if (!propose(scales[precision])) return null;
                    combination = new Combination(problem, weights);
                }
                if (!combination.step()) return null;
                cut = combination.cut;
                if (cut != null) break;
                combination = null;
                weights.clear();
                row = 0;
                precision++;
                if (budget.workerYieldRequested()) return null;
            }
            var result = new Result(point, cut, proposal.phaseOneInfeasible(), proposal.work(), budget,
                    owner.projectionMemory, integerPoint);
            owner.projectionMemory = 0;
            owner.lifting = null;
            return result;
        }

        private boolean propose(int bits) {
            while (row < source.size()) {
                budget.charge(1);
                double value = proposal.dual()[row];
                int parent = source.get(row++);
                if (bits != 0) merge(parent, weight(value, maximum, bits));
                else if (value > 0 && Double.isFinite(value)) {
                    long[] fraction = approximate(value);
                    if (fraction == null) return true; // Empty weights reject this proposal.
                    if (fraction[0] != 0) {
                        fractions.put(parent, fraction);
                        var next = BigInteger.valueOf(fraction[1]);
                        integer(Math.max(denominator.bitLength(), next.bitLength()));
                        denominator = multiply(denominator.divide(denominator.gcd(next)), next);
                        if (denominator.bitLength() > 256) return true;
                    }
                }
                if (budget.workerYieldRequested()) return false;
            }
            if (bits == 0) {
                if (rational == null) rational = fractions.entrySet().iterator();
                while (rational.hasNext()) {
                    budget.charge(1);
                    var entry = rational.next();
                    var fraction = entry.getValue();
                    integer(denominator.bitLength());
                    weights.put(entry.getKey(), multiply(BigInteger.valueOf(fraction[0]), denominator.divide(BigInteger.valueOf(fraction[1]))));
                    if (budget.workerYieldRequested()) return false;
                }
            }
            if (objective >= 0) merge(objective, bits == 0 ? denominator : weight(1, maximum, bits));
            return true;
        }

        private void merge(int parent, BigInteger value) {
            if (value.signum() > 0) weights.merge(parent, value, CountLpLearning.this::add);
        }
    }

    private long[] approximate(double value) {
        if (value > 1e9) return null;
        double remainder = value;
        long p0 = 0, p1 = 1, q0 = 1, q1 = 0;
        for (int step = 0; step < 32; step++) {
            budget.charge(1);
            double whole = Math.floor(remainder);
            if (!Double.isFinite(whole) || whole > 1e9) return null;
            long part = (long) whole;
            if (q1 != 0 && part > (65536 - q0) / q1) return null;
            long q = part * q1 + q0;
            if (part != 0 && p1 > (Long.MAX_VALUE - p0) / part) return null;
            long p = part * p1 + p0;
            if (Math.abs(value - (double) p / q) <= 1e-8 * Math.max(1, value)) return new long[] { p, q };
            p0 = p1; p1 = p; q0 = q1; q1 = q;
            remainder = 1 / (remainder - whole);
        }
        return null;
    }

    private BigInteger weight(double value, double maximum, int precision) {
        if (!(value > 0) || !Double.isFinite(value)) return BigInteger.ZERO;
        if (precision <= 30) return BigInteger.valueOf(Math.round(value / maximum * (1L << precision)));
        // Divide as decimals before scaling: value/maximum as a double could
        // underflow even though a bounded integer multiplier is representable.
        BigDecimal ratio = BigDecimal.valueOf(value).divide(BigDecimal.valueOf(maximum), new MathContext(80, RoundingMode.HALF_EVEN));
        integer(precision);
        return ratio.multiply(new BigDecimal(BigInteger.ONE.shiftLeft(precision))).setScale(0, RoundingMode.HALF_UP).toBigIntegerExact();
    }

    /** Accumulate exact nonnegative parent combinations, divide by their
     * common coefficient divisor, and round the upper bound down. Only the
     * usefulness test depends on the branch box. */
    private final class Combination {
        private final Projection problem;
        private final Map<Integer, BigInteger> weights;
        private final Map<Integer, BigInteger> terms = new TreeMap<>();
        private final Iterator<Map.Entry<Integer, BigInteger>> parents;
        private Iterator<Map.Entry<Integer, BigInteger>> entries = Collections.emptyIterator();
        private BigInteger factor, bound = BigInteger.ZERO, divisor = BigInteger.ZERO, minimum = BigInteger.ZERO, slack;
        private boolean useful;
        private Cut cut;
        private int duplicate;
        private enum Pass { SUM, GCD, DIVIDE, MINIMUM, USEFUL, DISTINCT }
        private Pass pass = Pass.SUM;
        private ExactLinearProgram.Constraint consequence;

        Combination(Projection problem, Map<Integer, BigInteger> weights) {
            this.problem = problem;
            this.weights = weights;
            parents = weights.entrySet().iterator();
        }

        private void next(Pass next) {
            pass = next;
            entries = terms.entrySet().iterator();
        }

        boolean step() {
            if (weights.isEmpty()) return true;
            do {
                switch (pass) {
                    case SUM -> {
                        if (entries.hasNext()) {
                            budget.charge(1);
                            var term = entries.next();
                            terms.merge(term.getKey(), multiply(term.getValue(), factor), CountLpLearning.this::add);
                        } else if (parents.hasNext()) {
                            var parent = parents.next();
                            var row = problem.rows().get(parent.getKey());
                            factor = parent.getValue();
                            bound = add(bound, multiply(row.upper(), factor));
                            entries = row.terms().entrySet().iterator();
                        } else next(Pass.GCD);
                    }
                    case GCD -> {
                        if (entries.hasNext()) {
                            var value = entries.next().getValue();
                            if (value.signum() == 0) entries.remove();
                            else {
                                integer(Math.max(divisor.bitLength(), value.bitLength()));
                                divisor = divisor.gcd(value);
                            }
                        } else {
                            if (divisor.signum() == 0) divisor = BigInteger.ONE;
                            next(Pass.DIVIDE);
                        }
                    }
                    case DIVIDE -> {
                        if (entries.hasNext()) {
                            var term = entries.next();
                            integer(Math.max(term.getValue().bitLength(), divisor.bitLength()));
                            term.setValue(term.getValue().divide(divisor));
                        } else {
                            integer(Math.max(bound.bitLength(), divisor.bitLength()));
                            bound = IntegerBounds.floor(bound, divisor);
                            next(Pass.MINIMUM);
                        }
                    }
                    case MINIMUM -> {
                        if (entries.hasNext()) {
                            budget.charge(1);
                            var term = entries.next();
                            var endpoint = (term.getValue().signum() > 0 ? problem.low() : problem.high())[term.getKey()];
                            if (endpoint.signum() != 0)
                                minimum = add(minimum, integerDomains ? multiply(term.getValue(), endpoint) : term.getValue());
                        } else {
                            slack = subtract(bound, minimum);
                            useful = slack.signum() < 0;
                            next(Pass.USEFUL);
                        }
                    }
                    case USEFUL -> {
                        if (!useful && entries.hasNext()) {
                            budget.charge(1);
                            var term = entries.next();
                            int id = term.getKey();
                            var low = problem.low()[id];
                            var high = problem.high()[id];
                            useful = !low.equals(high) && (integerDomains ? multiply(term.getValue().abs(), subtract(high, low)) :
                                    term.getValue().abs()).compareTo(slack) > 0;
                        } else {
                            if (!useful) return true;
                            consequence = new ExactLinearProgram.Constraint(terms, bound);
                            pass = Pass.DISTINCT;
                        }
                    }
                    case DISTINCT -> {
                        if (duplicate == problem.rows().size()) {
                            cut = new Cut(consequence, weights, divisor);
                            return true;
                        }
                        budget.charge(1);
                        if (consequence.equals(problem.rows().get(duplicate++))) return true;
                    }
                }
            } while (!budget.workerYieldRequested());
            return false;
        }
    }

    private BigInteger multiply(BigInteger a, BigInteger b) {
        // These products belong to the exact parent combination, even when
        // their magnitudes exceed those of any input converted to a double.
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


}
