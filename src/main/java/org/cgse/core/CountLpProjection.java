// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;

/** The same shifted finite box feeds branch hints and exact cut reconstruction.
 * Only the numerical proposal uses shifted coordinates. Its parent indices
 * always refer to complete source rows, never to the appended box bounds. */
record CountLpProjection(int[] map, List<Constraint> reduced, List<Integer> source,
                         BigInteger[] cost, int objective, long entries) {
    // Both numerical representations first convert each operand to a double.
    static final int MAX_BITS = Double.MAX_EXPONENT + 1;

    static boolean bounded(BigInteger low, BigInteger high) {
        return low != null && high != null && low.compareTo(high) <= 0 && finite(low) && finite(high);
    }

    static boolean finite(BigInteger value) {
        return value.bitLength() < MAX_BITS || value.bitLength() == MAX_BITS && Double.isFinite(value.doubleValue());
    }

    /** Includes maps, shifted rows, upper endpoints and the lifted point. */
    static long bytes(List<Constraint> rows, int variables, CountLpStructure structure, PlanningBudget budget) {
        if (structure != null) return bytes(rows.size(), variables, structure.termCount);
        var size = new Size(rows, variables);
        size.step(budget, false);
        return size.bytes();
    }

    static long bytes(int rows, int variables, long terms) {
        long base = 4096L + 256L * variables + 384L * rows;
        return terms > (Long.MAX_VALUE - base) / 320L ? Long.MAX_VALUE : base + 320L * terms;
    }

    /** One visit per row. A hint can retain its private input snapshot
     * before the size of the reduced matrix is known. */
    static final class Size {
        private final List<Constraint> rows;
        private final int variables;
        private int scanned;
        private long terms;

        Size(List<Constraint> rows, int variables) {
            this.rows = rows;
            this.variables = variables;
        }

        boolean step(PlanningBudget budget, boolean sliced) {
            while (scanned < rows.size()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                terms += rows.get(scanned++).terms().size();
                if (sliced && scanned < rows.size() && budget.workerYieldRequested()) return false;
            }
            return true;
        }

        long terms() { return terms; }
        long bytes() { return CountLpProjection.bytes(rows.size(), variables, terms); }
    }

    CountLpProjection withoutMatrix() {
        return new CountLpProjection(map, List.of(), source, cost, objective, 0);
    }

    static CountLpProjection create(List<Constraint> rows, BigInteger[] low, BigInteger[] high,
                                    boolean integers, CountLpStructure structure, PlanningBudget budget) {
        var build = new Build(rows, low, high, integers, structure, budget);
        build.step(false);
        return build.result;
    }

    /** Exact shifting is shared by cold hints and learned relaxations. A
     * suspended build owns the partially shifted row and its coefficient cursor. */
    static final class Build {
        private final List<Constraint> rows;
        private final BigInteger[] low, high, width;
        private final boolean integers;
        private final CountLpStructure structure;
        private final PlanningBudget budget;
        private final int[] map;
        private final List<Constraint> reduced = new ArrayList<>();
        private final List<Integer> source = new ArrayList<>();
        private int variable, count, r, position, endpoint, objective;
        private long entries;
        private Constraint row;
        private BigInteger bound, maximum;
        private boolean positive;
        private ExactLinearProgram.RowBuilder terms;
        private Iterator<Map.Entry<Integer, BigInteger>> coefficients;
        private BigInteger[] cost;
        private CountLpProjection result;

        Build(List<Constraint> rows, BigInteger[] low, BigInteger[] high, boolean integers,
              CountLpStructure structure, PlanningBudget budget) {
            this.rows = rows;
            this.low = low;
            this.high = high;
            this.integers = integers;
            this.structure = structure;
            this.budget = budget;
            map = new int[low.length];
            width = new BigInteger[low.length];
            objective = structure == null ? -1 : structure.objective;
        }

        CountLpProjection result() { return result; }

        /** A completed null result declines an invalid or fixed box. */
        boolean step(boolean sliced) {
            while (variable < low.length) {
                budget.charge(1);
                int i = variable++;
                if (!bounded(low[i], high[i]) || !integers && !IntegerBounds.binary(low[i], high[i])) return true;
                if (low[i].equals(high[i])) map[i] = -1;
                else {
                    map[i] = count;
                    width[count] = integers ? subtract(high[i], low[i], budget) : BigInteger.ONE;
                    if (!finite(width[count])) return true;
                    count++;
                }
                if (count == 0 && variable == low.length) return true;
                if (sliced && budget.workerYieldRequested()) return false;
            }
            if (count == 0) return true;
            if (cost == null) {
                entries = count;
                cost = new BigInteger[count];
            }
            while (r < rows.size()) {
                if (row == null) {
                    row = rows.get(r);
                    if (row.terms().isEmpty()) budget.charge(1);
                    bound = row.upper();
                    terms = count == low.length ? null : new ExactLinearProgram.RowBuilder();
                    if (structure == null) {
                        positive = true;
                        if (!finite(bound)) return true;
                        maximum = BigInteger.ZERO;
                        coefficients = row.terms().entrySet().iterator();
                    } else {
                        maximum = structure.positiveSums[r];
                        position = structure.offsets[r];
                    }
                }
                if (structure == null) {
                    while (coefficients.hasNext()) {
                        budget.charge(1);
                        var term = coefficients.next();
                        if (!shift(term.getKey(), term.getValue())) return true;
                        if (sliced && budget.workerYieldRequested()) return false;
                    }
                    if (positive && row.terms().size() >= low.length / 2 &&
                            (objective < 0 || row.terms().size() > rows.get(objective).terms().size())) objective = r;
                } else {
                    // The structure owns validated Boolean columns and exact positive sums.
                    while (position < structure.offsets[r + 1]) {
                        budget.charge(1);
                        int id = structure.columns[position];
                        var coefficient = structure.coefficients[position++];
                        if (low[id].signum() != 0) bound = subtract(bound, coefficient, budget);
                        if (map[id] >= 0) {
                            if (terms != null) terms.add(map[id], coefficient);
                        } else if (coefficient.signum() > 0) maximum = subtract(maximum, coefficient, budget);
                        if (sliced && budget.workerYieldRequested()) return false;
                    }
                }
                if (bound.compareTo(maximum) < 0) {
                    if (!finite(bound) || reduced.size() >= Integer.MAX_VALUE - 8 - count) return true;
                    var shifted = terms != null ? terms.build(bound) :
                            bound.equals(row.upper()) ? row : new Constraint(row.terms(), bound);
                    reduced.add(shifted);
                    source.add(r);
                    entries += shifted.terms().size();
                }
                row = null;
                coefficients = null;
                r++;
                if (sliced && budget.workerYieldRequested()) return false;
            }
            while (endpoint < count) {
                budget.charge(1);
                int i = endpoint++;
                reduced.add(new Constraint(Map.of(i, BigInteger.ONE), width[i]));
                cost[i] = BigInteger.ZERO;
                if (sliced && budget.workerYieldRequested()) return false;
            }
            if (objective >= 0) {
                if (coefficients == null) coefficients = rows.get(objective).terms().entrySet().iterator();
                while (coefficients.hasNext()) {
                    budget.charge(1);
                    var term = coefficients.next();
                    int id = map[term.getKey()];
                    if (id >= 0) cost[id] = term.getValue().negate();
                    if (sliced && coefficients.hasNext() && budget.workerYieldRequested()) return false;
                }
            }
            // The lists have a single owner. No second matrix walk at handoff.
            result = new CountLpProjection(map, Collections.unmodifiableList(reduced),
                    Collections.unmodifiableList(source), cost, objective, entries);
            return true;
        }

        private boolean shift(int id, BigInteger coefficient) {
            if (id < 0 || id >= low.length || !finite(coefficient)) return false;
            positive &= coefficient.signum() > 0;
            if (low[id].signum() != 0) {
                var offset = integers ? multiply(coefficient, low[id], budget) : coefficient;
                bound = subtract(bound, offset, budget);
            }
            if (map[id] >= 0) {
                if (terms != null) terms.add(map[id], coefficient);
                if (coefficient.signum() > 0) {
                    var contribution = integers ? multiply(coefficient, width[map[id]], budget) : coefficient;
                    budget.operation(PlanningBudget.Operation.INTEGER, Math.max(maximum.bitLength(), contribution.bitLength()));
                    maximum = maximum.add(contribution);
                }
            }
            return true;
        }
    }

    private static BigInteger multiply(BigInteger a, BigInteger b, PlanningBudget budget) {
        budget.operation(PlanningBudget.Operation.INTEGER, Math.max(a.bitLength(), b.bitLength()));
        return a.multiply(b);
    }

    private static BigInteger subtract(BigInteger a, BigInteger b, PlanningBudget budget) {
        budget.operation(PlanningBudget.Operation.INTEGER, Math.max(a.bitLength(), b.bitLength()));
        return a.subtract(b);
    }
}
