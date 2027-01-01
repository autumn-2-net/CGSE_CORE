// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Row Hermite reduction: expose integer equalities in the original coordinates. */
final class CountHermite implements AutoCloseable {

    private final PlanningBudget budget;
    private final int variables;
    private final List<CountProof.Row> axioms = new ArrayList<>();
    private final List<ExactLinearProgram.Constraint> cuts = new ArrayList<>();
    private final Set<ExactLinearProgram.Constraint> known;
    private CountEqualityTable table;
    private int selected = -1, visited = -1;
    private boolean above;
    private int rank, column, columns, proposedRow;
    private final List<CountProof.Combination> steps = new ArrayList<>();
    private final List<ExactLinearProgram.Constraint> proposed = new ArrayList<>();
    private int[] original;
    private long work, memory;
    private boolean complete;

    CountHermite(List<ExactLinearProgram.Constraint> rows, int variables, PlanningBudget budget) {
        this.budget = budget;
        this.variables = variables;
        var pairs = CountEqualityPairs.select(rows, variables, budget);
        if (pairs == null) {
            known = Set.of();
            complete = true;
            return;
        }
        known = pairs.known;
        memory = pairs.memory;
        try {
            work = PlanningBudget.units(pairs.ticks);
            axioms.addAll(pairs.axioms);
            table = new CountEqualityTable(pairs, budget, this::charge);
            original = table.original;
            columns = original.length;
        } catch (CountEqualityTable.Declined declined) {
            close();
            complete = true;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    boolean step() {
        if (complete) return true;
        budget.checkpoint();
        try {
            if (!table.load()) return false;
            if (table.pending()) {
                table.advance(this::subtract);
                return false;
            }
            if (column == columns || rank == table.size()) return finish(true);
            if (!above) {
                // Select from the current column only, preserving row order
                // for ties. The pivot is stable until the next row addition.
                var active = table.column(column);
                for (Integer i = active.higher(Math.max(rank - 1, visited)); i != null; i = active.higher(i)) {
                    charge();
                    var value = table.row(i).get(column).abs();
                    if (selected < 0 || value.compareTo(table.row(selected).get(column).abs()) < 0)
                        selected = i;
                    visited = i;
                    if (value.equals(BigInteger.ONE)) break;
                    if (budget.yieldRequested()) return false;
                }
                visited = -1;
                if (selected < 0) {
                    charge();
                    column++;
                    return false;
                }
                table.swapRows(rank, selected);
                selected = -1;
                var pivot = table.row(rank);
                if (pivot.get(column).signum() < 0) {
                    pivot.terms.replaceAll((key, value) -> negate(value));
                    pivot.weights.replaceAll((key, value) -> negate(value));
                    pivot.rhs = negate(pivot.rhs);
                }
                Integer next = active.higher(rank);
                if (next != null) {
                    table.begin(next, rank, table.row(next).get(column).divide(pivot.get(column)));
                    table.advance(this::subtract);
                    return false;
                }
                above = true;
            }
            // Reduction above the pivot cannot change any other row that
            // remains to be visited. Resume with its next incident row.
            for (Integer i = table.column(column).higher(visited); i != null && i < rank; i = table.column(column).higher(i)) {
                charge();
                visited = i;
                var qr = table.row(i).get(column).divideAndRemainder(table.row(rank).get(column));
                var q = qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0];
                if (q.signum() != 0) {
                    table.begin(i, rank, q);
                    if (!table.advance(this::subtract)) return false;
                }
                if (budget.yieldRequested()) return false;
            }
            visited = -1;
            above = false;
            rank++;
            column++;
            return false;
        } catch (CountEqualityTable.Declined declined) {
            return finish(false);
        }
    }

    private BigInteger negate(BigInteger value) {
        charge();
        return value.negate();
    }

    private BigInteger subtract(BigInteger value, BigInteger factor, BigInteger term) {
        charge();
        var result = value.subtract(factor.multiply(term));
        if (result.bitLength() > 512) throw new CountEqualityTable.Declined();
        return result;
    }

    private boolean finish(boolean reduced) {
        if (reduced && proposedRow < table.size()) {
            var row = table.row(proposedRow++);
            BigInteger gcd = BigInteger.ZERO;
            for (var value : row.terms.values()) {
                charge();
                gcd = gcd.gcd(value);
            }
            if (gcd.signum() == 0) gcd = BigInteger.ONE;
            for (int sign : new int[] { 1, -1 }) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (var term : row.terms.entrySet()) {
                    charge();
                    terms.put(original[term.getKey()], term.getValue().multiply(BigInteger.valueOf(sign)).divide(gcd));
                }
                var qr = row.rhs.multiply(BigInteger.valueOf(sign)).divideAndRemainder(gcd);
                var cut = new ExactLinearProgram.Constraint(terms, qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0]);
                boolean gap = qr[1].signum() != 0;
                if (!gap && (known.contains(cut) || terms.isEmpty() && cut.upper().signum() >= 0)) continue;
                // The sparse proof rows outlive the arithmetic pass.
                long bytes = 384L + 224L * (terms.size() + (long) row.weights.size());
                if (!budget.tryReserve(bytes)) return finish(false);
                memory += bytes;
                var parents = new TreeMap<Integer, BigInteger>();
                for (var term : row.weights.entrySet()) {
                    charge();
                    BigInteger value = term.getValue().multiply(BigInteger.valueOf(sign));
                    parents.put(2 * term.getKey() + (value.signum() < 0 ? 1 : 0), value.abs());
                }
                steps.add(new CountProof.Combination(parents, gcd, CountProof.row(cut)));
                proposed.add(cut);
                // Opposite integral roundings of a nonintegral equality
                // sum to 0 <= -1. Replay the two cuts before closing.
                if (gap && sign < 0) {
                    int end = axioms.size() + steps.size();
                    var empty = new ExactLinearProgram.Constraint(Map.of(), BigInteger.ONE.negate());
                    steps.add(new CountProof.Combination(Map.of(end - 2, BigInteger.ONE, end - 1, BigInteger.ONE),
                            BigInteger.ONE, CountProof.row(empty)));
                    proposed.add(empty);
                    proposedRow = table.size();
                    break;
                }
            }
            return false;
        }
        if (reduced && !steps.isEmpty()) {
            var proof = new CountProof.Derivation("row_hermite_original_coordinates", variables, axioms, steps);
            if (verified(proof)) {
                cuts.addAll(proposed);
                budget.exportProof(sink -> sink.add(proof));
            }
        }
        complete = true;
        budget.note("count_hermite", "rank=" + rank + "; cuts=" + cuts.size() + "; complete=" + reduced + "; work=" + work);
        return true;
    }

    private boolean verified(CountProof.Derivation proof) {
        long before = budget.threadTicks();
        var result = CountProof.replay(proof, budget, CountProof::verify);
        work += budget.workSince(before);
        return result == CountProof.Verdict.VERIFIED;
    }

    private void charge() {
        budget.charge(1);
        work++;
    }

    List<ExactLinearProgram.Constraint> cuts() {
        return List.copyOf(cuts);
    }

    boolean projected() { return original != null && columns < variables; }

    // Only the verified cuts and their exact premises need a visit here.
    // Keep the original intervals instead of restarting all unrelated rows.
    boolean intersect(BigInteger[] lower, BigInteger[] upper) {
        for (var row : cuts)
            if (!meet(row.terms(), row.upper(), lower, upper)) return false;
        for (var row : axioms)
            if (!meet(row.terms(), row.upper(), lower, upper)) return false;
        return true;
    }

    private boolean meet(Map<Integer, BigInteger> terms, BigInteger rhs, BigInteger[] low, BigInteger[] high) {
        BigInteger minimum = BigInteger.ZERO;
        int missing = -1;
        for (var term : terms.entrySet()) {
            charge();
            int i = term.getKey();
            BigInteger value = term.getValue().signum() < 0 ? high[i] : low[i];
            if (value == null) {
                if (missing >= 0) return true;
                missing = i;
            } else {
                if (value.bitLength() > 2048) return true;
                minimum = CountBounds.addProduct(minimum, term.getValue(), value);
            }
        }
        BigInteger slack = rhs.subtract(minimum);
        if (missing >= 0) {
            BigInteger next = CountBounds.lowerQuotient(slack, terms.get(missing));
            if (next.bitLength() <= 2048) low[missing] = low[missing].max(next);
            return true;
        }
        if (slack.signum() < 0) return false;
        for (var term : terms.entrySet()) {
            charge();
            int i = term.getKey();
            BigInteger value = term.getValue();
            BigInteger next = CountBounds.tightenedEnd(slack, value, low[i], high[i]);
            if (next == null || next.bitLength() > 2048) continue;
            if (value.signum() > 0) high[i] = next;
            else low[i] = next;
        }
        return true;
    }

    @Override
    public void close() {
        if (table != null) table.close();
        table = null;
        budget.release(memory);
        memory = 0;
    }
}
