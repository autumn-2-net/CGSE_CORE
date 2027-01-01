// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** One pass over an immutable count box. The portfolio can request the
 * matching test on the same incidence stream as the view metadata. */
final class CountShapeScan {
    private static final BigInteger MINUS_ONE = BigInteger.ONE.negate();
    private final List<ExactLinearProgram.Constraint> rows;
    private final BigInteger[] low, high;
    private CountMeetInMiddle.Admission matching;
    private CountModelViews.Shape result;
    private Iterator<Map.Entry<Integer, BigInteger>> entries;
    private int column, index;
    private long terms, unitTerms, demand, supply, unitDemand, unitSupply;
    private int bits = 1, unfixed, possibleGroups, resourceRow = -1, widest, unitRows, weightedRows;
    private int weightedSizes, violations;
    private boolean uniformRows = true, weightedPair, coupledRow, weighted, binary = true, zeroCorner = true;
    private int signs, freeTerms;
    private BigInteger first;
    private boolean equal, unit, weightedFree;

    CountShapeScan(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, boolean join) {
        this.rows = rows;
        this.low = low;
        this.high = high;
        if (join) matching = new CountMeetInMiddle.Admission();
    }

    CountModelViews.Shape result() { return result; }
    boolean matching() { return matching != null && matching.supported(); }
    boolean preferredBoolean() { return binary && unfixed != 0 && !weightedFree; }
    boolean mayUseWeightedLp() { return binary && weightedFree; }

    boolean step(PlanningBudget budget, boolean resumable) {
        if (result != null) return true;
        budget.checkpoint();
        while (column < low.length) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int i = column++;
            if (high[i] == null) matching = null;
            if (!low[i].equals(high[i])) {
                unfixed++;
                if (binary) binary = IntegerBounds.consecutive(low[i], high[i]);
            }
            if (low[i].signum() != 0) zeroCorner = false;
            if (resumable && budget.yieldRequested()) return false;
        }
        while (index < rows.size()) {
            var row = rows.get(index);
            if (entries == null) {
                signs = freeTerms = 0;
                first = null;
                equal = unit = true;
                entries = row.terms().entrySet().iterator();
            }
            while (entries.hasNext()) {
                budget.charge(1);
                var term = entries.next();
                int id = term.getKey();
                var coefficient = term.getValue();
                terms++;
                bits = Math.max(bits, coefficient.bitLength());
                if (matching != null) matching.add(coefficient, low[id], high[id]);
                if (coefficient.signum() != 0 && !low[id].equals(high[id])) {
                    signs |= coefficient.signum() > 0 ? 1 : 2;
                    freeTerms++;
                    if (unit) unit = coefficient.equals(BigInteger.ONE) || coefficient.equals(MINUS_ONE);
                    if (first == null) first = coefficient;
                    else equal &= first.equals(coefficient);
                }
                if (resumable && budget.yieldRequested()) return false;
            }
            finishRow(row);
            index++;
            entries = null;
        }
        // Price only a broad capacity backed by enough unit incidences.
        boolean price = unitRows >= 2 && unitTerms >= widest && (long) widest * widest > terms;
        boolean priced = demand != 0 && supply != 0 && demand + supply >= unfixed && weightedRows > 0;
        result = new CountModelViews.Shape(low.length, terms, bits, unfixed,
                uniformRows && possibleGroups >= 2 && unfixed >= 4,
                price ? resourceRow : -1, price && weightedRows == 1, weightedPair, weighted && coupledRow, violations,
                priced, unfixed > 0 && unitSupply >= unfixed && unitDemand >= unfixed, binary);
        return true;
    }

    private void finishRow(ExactLinearProgram.Constraint row) {
        if (matching != null) matching.finishRow(!unit, row.upper());
        weightedFree |= !unit;
        // Opposite raw faces have equal arity and both include a
        // non-unit term. Fixed terms are still in the declared row.
        int size = row.terms().size();
        if (zeroCorner && row.upper().signum() < 0) violations++;
        if (size >= 2 && size <= CountEqualitySupport.MAX_TERMS && (!unit || freeTerms != size)) {
            int bit = 1 << size;
            weightedPair |= (weightedSizes & bit) != 0;
            weightedSizes |= bit;
        }
        coupledRow |= size >= 2;
        weighted |= !unit || freeTerms != size;
        uniformRows &= signs != 3;
        if (freeTerms >= 2) {
            if (signs == 1) supply += freeTerms;
            if (signs == 2) demand += freeTerms;
        }
        if (signs == 1 && equal && freeTerms >= 2) possibleGroups++;
        if (unit && freeTerms >= 2) {
            unitRows++;
            unitTerms += freeTerms;
            if (signs == 1) unitSupply += freeTerms;
            if (signs == 2) unitDemand += freeTerms;
        }
        if (!unit && freeTerms >= 2) weightedRows++;
        if (!equal && signs == 1 && freeTerms > widest) {
            resourceRow = index;
            widest = freeTerms;
        }
    }
}
