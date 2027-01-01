// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Request-local row pairing shared by lattice attempts; it contains no search conclusions. */
final class CountLatticeStructure implements AutoCloseable {

    // Face choices only change the right hand side. Select pivots on the
    // shared coefficients first and evaluate just those two projections.
    record Equation(Map<Integer, BigInteger> terms, BigInteger upper, BigInteger lower) {
        BigInteger project(ExactRational[] point, Face orientation, PlanningBudget budget) {
            if (lower == null) return upper;
            budget.charge(1);
            if (orientation == Face.MIDDLE) return lower.add(upper).shiftRight(1);
            if (orientation == Face.UPPER) return upper;
            if (orientation == Face.LOWER) return lower;
            ExactRational value = ExactRational.ZERO;
            for (var term : terms.entrySet()) {
                budget.charge(1);
                value = value.add(point[term.getKey()].multiply(ExactRational.of(term.getValue())));
            }
            return value.floor().max(lower).min(upper);
        }
    }

    enum Face { RELAXATION, MIDDLE, UPPER, LOWER }

    private final List<ExactLinearProgram.Constraint> rows;
    private final PlanningBudget budget;
    private final List<Equation> equations = new ArrayList<>();
    private boolean hasBands;
    private long memory, magnitudeBytes;

    private CountLatticeStructure(List<ExactLinearProgram.Constraint> rows, PlanningBudget budget) {
        this.rows = rows;
        this.budget = budget;
    }

    static CountLatticeStructure create(List<ExactLinearProgram.Constraint> rows, PlanningBudget budget) {
        try (var build = new Build(rows, budget)) {
            while (!build.step()) { /* Direct, non-scheduled callers. */ }
            return build.take();
        }
    }

    /** Pair on the original constraint order. Only after the exact pass is
     * complete can we tell whether a second pass for intervals is needed. */
    static final class Build implements AutoCloseable {
        private final List<ExactLinearProgram.Constraint> rows;
        private final PlanningBudget budget;
        private final Map<ExactLinearProgram.RowKey, BigInteger> known = new HashMap<>();
        private final Set<ExactLinearProgram.RowKey> included = new HashSet<>();
        private long bytes, magnitude, retained = 256;
        private int index, pass;
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private Map<Integer, BigInteger> opposite;
        private CountLatticeStructure result;

        Build(List<ExactLinearProgram.Constraint> rows, PlanningBudget budget) {
            this.rows = rows;
            this.budget = budget;
            bytes = 1024L + 256L * rows.size();
        }

        boolean step() {
            while (pass < 4) {
                if (index == rows.size()) {
                    if (pass == 0) {
                        if (!budget.tryReserveSpare(bytes)) return true;
                        result = new CountLatticeStructure(rows, budget);
                        result.memory = bytes;
                        result.magnitudeBytes = magnitude;
                    } else if (pass == 2 && result.equations.size() >= 2) break;
                    pass++;
                    index = 0;
                    continue;
                }
                var row = rows.get(index);
                if (terms == null) {
                    budget.charge(1);
                    terms = row.terms().entrySet().iterator();
                    if (pass == 0) {
                        long size = (row.upper().bitLength() + 7L) / 8;
                        bytes += 16L + size;
                        magnitude = Math.max(magnitude, size);
                    } else if (pass >= 2 && row.terms().size() >= 2 && !included.contains(row.key())) {
                        opposite = new HashMap<>();
                    }
                }
                while (terms.hasNext()) {
                    budget.charge(1);
                    var term = terms.next();
                    if (pass == 0) {
                        long bits = term.getValue().bitLength() + 7L;
                        bytes += 128L + bits / 4;
                        magnitude = Math.max(magnitude, bits / 8);
                    } else if (opposite != null) {
                        budget.charge(1);
                        opposite.put(term.getKey(), term.getValue().negate());
                    }
                    if (budget.yieldRequested()) return false;
                }
                if (pass == 1) known.merge(row.key(), row.upper(), BigInteger::min);
                if (opposite != null) pair(row);
                opposite = null;
                terms = null;
                index++;
                if (budget.yieldRequested()) return false;
            }
            budget.release(bytes - retained);
            result.memory = retained;
            return true;
        }

        private void pair(ExactLinearProgram.Constraint row) {
            var reverse = new ExactLinearProgram.RowKey(opposite);
            var bound = known.get(reverse);
            if (bound == null) return;
            var low = bound.negate();
            if (pass == 2 ? !row.upper().equals(low) : row.upper().compareTo(low) < 0) return;
            if (pass == 3) {
                budget.charge(1);
                retained += (low.bitLength() + 7L) / 8;
                result.hasBands = true;
            }
            result.equations.add(new Equation(row.terms(), row.upper(), pass == 2 ? null : low));
            retained += 64L;
            included.add(row.key());
            included.add(reverse);
        }

        CountLatticeStructure take() {
            var table = result;
            result = null;
            return table;
        }

        @Override public void close() {
            if (result != null) result.close();
            result = null;
        }
    }

    boolean matches(List<ExactLinearProgram.Constraint> candidate, PlanningBudget owner) {
        return memory != 0 && rows == candidate && budget == owner;
    }

    List<Face> faces() {
        return hasBands ? List.of(Face.values()) : List.of(Face.RELAXATION);
    }

    boolean usable() {
        return equations.size() >= 2;
    }

    long workspaceBytes(BigInteger[] lower, BigInteger[] upper) {
        long magnitude = magnitudeBytes;
        for (int i = 0; i < lower.length; i++) {
            budget.charge(1);
            magnitude = Math.max(magnitude, (Math.max(lower[i].bitLength(), upper[i].bitLength()) + 7L) / 8);
        }
        return 2048L + (512L + 8L * magnitude) * lower.length + (64L + 2L * magnitude) * equations.size();
    }

    List<Equation> equations() { return equations; }

    @Override
    public void close() {
        equations.clear();
        budget.release(memory);
        memory = 0;
    }
}
