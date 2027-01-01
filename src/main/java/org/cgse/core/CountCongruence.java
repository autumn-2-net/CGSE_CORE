// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Necessary integer equalities: sparse unimodular elimination, independently checked. */
final class CountCongruence implements AutoCloseable {

    private static final int MAX_BITS = 512;
    private final PlanningBudget budget;
    private final int variables;
    private final List<CountProof.Row> axioms = new ArrayList<>();
    private CountEqualityTable table;
    private int other, seeking, bestRow = -1, bestColumn;
    private Iterator<Map.Entry<Integer, BigInteger>> scanning;
    private int pivot;
    private long workTicks, memory;
    private boolean complete, infeasible, positioned;

    CountCongruence(List<ExactLinearProgram.Constraint> rows, int variables, PlanningBudget budget) {
        this.budget = budget;
        this.variables = variables;
        try {
            var pairs = CountEqualityPairs.select(rows, variables, budget);
            if (pairs == null) throw new CountEqualityTable.Declined();
            memory += pairs.memory;
            workTicks += pairs.ticks;
            axioms.addAll(pairs.axioms);
            table = new CountEqualityTable(pairs, budget, this::scan);
        } catch (CountEqualityTable.Declined declined) {
            complete = true;
            releaseWorkspace();
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    /** Resume an exact smallest-pivot scan; a unit is already minimal. */
    private boolean selectPivot() {
        while (seeking < table.size()) {
            if (scanning == null) {
                scan();
                scanning = table.row(seeking).terms.entrySet().iterator();
            }
            while (scanning.hasNext()) {
                var term = scanning.next();
                scan();
                var value = term.getValue().abs();
                if (bestRow < 0 || value.compareTo(table.row(bestRow).get(bestColumn).abs()) < 0) {
                    bestRow = seeking;
                    bestColumn = term.getKey();
                    if (value.equals(BigInteger.ONE)) return true;
                }
                if (budget.yieldRequested()) return false;
            }
            scanning = null;
            if (table.row(seeking).terms.isEmpty() && table.row(seeking).rhs.signum() != 0)
                return reject(seeking);
            seeking++;
            if (budget.yieldRequested()) return false;
        }
        return true;
    }

    boolean step() {
        if (complete) return true;
        budget.checkpoint();
        try {
            if (!table.load()) return false;
            if (pivot == table.size()) return complete = true;
            if (!positioned) {
                if (!selectPivot()) return false;
                if (complete || bestRow < 0) return complete = true;
                scanning = null;
                table.swapRows(pivot, bestRow);
                table.swapColumns(pivot, bestColumn);
                positioned = true;
            }
            var row = table.row(pivot);
            var divisor = row.get(pivot);
            if (!table.pending()) {
                Integer next = table.column(pivot).higher(pivot);
                if (next == null) {
                    // The pivot is now the only nonzero in its column:
                    // all earlier rows are already diagonal.
                    Integer column = row.terms.higherKey(pivot);
                    if (column != null) {
                        var q = quotient(row.get(column), divisor);
                        if (q.signum() != 0) table.set(pivot, column, subtract(row.get(column), q, divisor));
                        if (row.get(column).signum() != 0) table.swapColumns(column, pivot);
                        return false;
                    }
                    integer(Math.max(row.rhs.bitLength(), divisor.bitLength()));
                    if (row.rhs.remainder(divisor).signum() != 0) return reject(pivot);
                    seeking = ++pivot;
                    bestRow = -1;
                    positioned = false;
                    return false;
                }
                other = next;
                var q = quotient(table.row(other).get(pivot), divisor);
                if (q.signum() != 0) table.begin(other, pivot, q);
            }
            if (table.pending() && !table.advance(this::subtract)) return false;
            if (table.row(other).get(pivot).signum() != 0) table.swapRows(other, pivot);
            return false;
        } catch (CountEqualityTable.Declined declined) {
            return complete = true;
        }
    }

    private BigInteger quotient(BigInteger numerator, BigInteger denominator) {
        integer(Math.max(numerator.bitLength(), denominator.bitLength()));
        return numerator.divide(denominator);
    }

    private BigInteger subtract(BigInteger value, BigInteger q, BigInteger source) {
        scan();
        if (source.signum() == 0) return value;
        integer(q.bitLength() + source.bitLength());
        integer(Math.max(value.bitLength(), q.bitLength() + source.bitLength()) + 1);
        var result = value.subtract(q.multiply(source));
        if (oversized(result)) throw new CountEqualityTable.Declined();
        return result;
    }

    private boolean reject(int id) {
        // Compact the premise list too. Each retained premise is still an
        // original opposite pair, never a transformed or guessed equation.
        var weights = new ArrayList<BigInteger>();
        var premises = new ArrayList<CountProof.Row>();
        for (var term : table.row(id).weights.entrySet()) {
            scan();
            int at = 2 * term.getKey();
            premises.add(axioms.get(at));
            premises.add(axioms.get(at + 1));
            weights.add(term.getValue());
            weights.add(BigInteger.ZERO);
        }
        var proof = new CountProof.Divisibility("compiled_integer_equalities", variables, premises, weights);
        // Unimodular column operations preserve coefficient GCDs. Rebuild the
        // signed combination of paired ORIGINAL rows; no transformed matrix or
        // numerical status is trusted by this independent checker.
        long before = budget.threadTicks();
        infeasible = CountProof.replay(proof, budget, CountProof::verify) == CountProof.Verdict.VERIFIED;
        workTicks += budget.threadTicks() - before;
        if (infeasible) {
            budget.exportProof(sink -> sink.add(proof));
            budget.note("count_congruence", "verified_infeasible; equalities=" + table.size() +
                    "; support=" + table.original.length + "; work=" + work());
        }
        return complete = true;
    }

    private static boolean oversized(BigInteger value) { return value.bitLength() > MAX_BITS; }
    private long work() { return PlanningBudget.units(workTicks); }
    private void scan() {
        workTicks += budget.operation(PlanningBudget.Operation.SCAN, 0);
    }
    private void integer(int bits) {
        workTicks += budget.operation(PlanningBudget.Operation.INTEGER, bits);
    }
    boolean infeasible() { return infeasible; }
    private void releaseWorkspace() {
        if (table != null) table.close();
        table = null;
        scanning = null;
        axioms.clear();
        budget.release(memory);
        memory = 0;
    }
    @Override public void close() { releaseWorkspace(); }
}
