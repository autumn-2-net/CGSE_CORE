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
            budget.check();
            if (orientation == Face.MIDDLE) return lower.add(upper).shiftRight(1);
            if (orientation == Face.UPPER) return upper;
            if (orientation == Face.LOWER) return lower;
            ExactRational value = ExactRational.ZERO;
            for (var term : terms.entrySet()) {
                budget.check();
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
        long bytes = 1024L + 256L * rows.size();
        long magnitudeBytes = 0;
        for (var row : rows) {
            budget.check();
            long upperBytes = (row.upper().bitLength() + 7L) / 8;
            bytes += 16L + upperBytes;
            magnitudeBytes = Math.max(magnitudeBytes, upperBytes);
            for (var coefficient : row.terms().values()) {
                budget.check();
                bytes += 128L + (coefficient.bitLength() + 7L) / 4;
                magnitudeBytes = Math.max(magnitudeBytes, (coefficient.bitLength() + 7L) / 8);
            }
        }
        if (!budget.tryReserveSpare(bytes)) return null;
        CountLatticeStructure result = new CountLatticeStructure(rows, budget);
        result.memory = bytes;
        result.magnitudeBytes = magnitudeBytes;
        try {
            var known = new HashMap<ExactLinearProgram.RowKey, BigInteger>();
            for (var row : rows) {
                budget.check();
                budget.charge(row.terms().size());
                known.merge(row.key(), row.upper(), BigInteger::min);
            }
            Set<ExactLinearProgram.RowKey> included = new HashSet<>();
            for (var row : rows) {
                budget.check();
                budget.charge(row.terms().size());
                var key = row.key();
                if (row.terms().size() < 2 || included.contains(key)) continue;
                var opposite = opposite(row, budget);
                if (!row.upper().negate().equals(known.get(opposite))) continue;
                result.equations.add(new Equation(row.terms(), row.upper(), null));
                included.add(key);
                included.add(opposite);
            }
            // Match the original ordering: exact equations first, then the
            // first orientation of each remaining interval in input order.
            if (result.equations.size() < 2) for (var row : rows) {
                budget.check();
                budget.charge(row.terms().size());
                var key = row.key();
                if (row.terms().size() < 2 || included.contains(key)) continue;
                var opposite = opposite(row, budget);
                BigInteger reverse = known.get(opposite);
                if (reverse == null || row.upper().compareTo(reverse.negate()) < 0) continue;
                result.equations.add(new Equation(row.terms(), row.upper(), reverse.negate()));
                result.hasBands = true;
                included.add(key);
                included.add(opposite);
            }
            long retained = 256L + 64L * result.equations.size();
            for (var interval : result.equations) if (interval.lower() != null) {
                budget.check();
                retained += (interval.lower().bitLength() + 7L) / 8;
            }
            budget.release(bytes - retained);
            result.memory = retained;
            return result;
        } catch (RuntimeException | Error failure) {
            result.close();
            throw failure;
        }
    }

    private static ExactLinearProgram.RowKey opposite(ExactLinearProgram.Constraint row, PlanningBudget budget) {
        Map<Integer, BigInteger> opposite = new HashMap<>();
        for (var term : row.terms().entrySet()) {
            budget.check();
            opposite.put(term.getKey(), term.getValue().negate());
        }
        return new ExactLinearProgram.RowKey(opposite);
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
            budget.check();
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
