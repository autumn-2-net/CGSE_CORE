// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;

/**
 * The same live, nonzero row supports feed table elimination and cutset
 * scoring. Only the former needs shifted rows and space for fill-in.
 */
final class CountPrimalGraph implements AutoCloseable {
    private final List<Constraint> input;
    private final PlanningBudget budget;
    private final BitSet live, support = new BitSet();
    private final int vertices;
    private final BigInteger[] shift;
    final BitSet[] edges;
    final List<Constraint> shifted = new ArrayList<>();

    private final int[] ids;
    private int vertex, index, member, degree, neighbour;
    private Iterator<Map.Entry<Integer, BigInteger>> entries;
    private BigInteger bound;
    private ExactLinearProgram.RowBuilder rewrite;
    private long bytes, rowBytes;
    boolean refused, impossible, clique;

    CountPrimalGraph(List<Constraint> input, BitSet live, int columns, BigInteger[] shift, PlanningBudget budget) {
        this.input = input;
        this.live = live;
        vertices = live.cardinality();
        this.shift = shift;
        this.budget = budget;
        edges = new BitSet[columns];
        ids = new int[vertices];
    }

    boolean step() {
        do {
            if (vertex >= 0) {
                vertex = live.nextSetBit(vertex);
                if (vertex < 0) continue;
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                edges[vertex++] = shift == null ? new BitSet(0) : new BitSet(edges.length);
            } else if (index == input.size()) return true;
            else if (entries == null) {
                var row = input.get(index);
                entries = row.terms().entrySet().iterator();
                if (!entries.hasNext()) budget.operation(PlanningBudget.Operation.SCAN, 0);
                bound = row.upper();
                degree = member = neighbour = 0;
            } else if (entries.hasNext()) {
                budget.charge(1);
                var term = entries.next();
                int id = term.getKey();
                if (term.getValue().signum() == 0) continue;
                if (live.get(id)) {
                    support.set(id);
                    ids[degree++] = id;
                }
                if (shift != null && shift[id].signum() != 0)
                    bound = subtract(bound, term.getValue(), shift[id], budget);
            } else if (shift == null && degree == vertices) {
                // Every live pair occurs in this row. No cut can leave two blocks.
                clique = true;
                return true;
            } else if (!link(input.get(index))) return true;
        } while (budget.continueTurn());
        return false;
    }

    private boolean link(Constraint row) {
        if (shift != null && rewrite == null && member == 0 && degree > 0 && degree < row.terms().size()) {
            long storage = 192L * degree;
            if (!budget.tryReserveSpare(storage)) {
                refused = true;
                return false;
            }
            rowBytes += storage;
            rewrite = new ExactLinearProgram.RowBuilder();
        }
        if (member == degree) {
            if (shift != null) {
                if (degree == 0) impossible = bound.signum() < 0;
                else if (rewrite != null) shifted.add(rewrite.build(bound));
                else shifted.add(bound.equals(row.upper()) ? row : new Constraint(row.terms(), bound));
            }
            support.clear();
            entries = null;
            rewrite = null;
            index++;
            return !impossible;
        }
        int id = ids[member];
        int words = (support.length() + 63) >>> 6;
        // Dense supports benefit from a native word union. A few high
        // column ids must not force a full-width operation per neighbour.
        if (degree > 1 && degree - 1 < words) {
            if (neighbour == 0) budget.operation(PlanningBudget.Operation.INTEGER, 0);
            if (neighbour == member) neighbour++;
            if (neighbour < degree) {
                int other = ids[neighbour++];
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (!grow(id, other + 1)) return false;
                edges[id].set(other);
                if (neighbour < degree) return true;
            }
        } else if (degree > 1) {
            budget.wordOperations(1, words);
            if (!grow(id, support.length())) return false;
            edges[id].or(support);
            edges[id].clear(id);
        }
        if (rewrite != null) rewrite.add(id, row.terms().get(id));
        member++;
        neighbour = 0;
        return true;
    }

    private boolean grow(int id, int length) {
        var target = edges[id];
        if (length <= target.size()) return true;
        // The elimination owner funds fill-in up front. Only the cutset
        // graph grows, paying for the old and new words during a resize.
        int words = Math.max(2 * (target.size() >>> 6), (length + 63) >>> 6);
        long storage = 8L * words;
        if (!budget.tryReserveSpare(storage)) {
            refused = true;
            return false;
        }
        bytes += storage;
        edges[id] = new BitSet(words << 6);
        edges[id].or(target);
        long old = target.size() / 8L;
        budget.release(old);
        bytes -= old;
        return true;
    }

    static BigInteger subtract(BigInteger bound, BigInteger coefficient, BigInteger value, PlanningBudget budget) {
        budget.operation(PlanningBudget.Operation.INTEGER, Math.max(coefficient.bitLength(), value.bitLength()));
        return bound.subtract(coefficient.multiply(value));
    }

    /** Shifted rows remain in live buckets after the graph itself is released. */
    long takeRowBytes() {
        long held = rowBytes;
        rowBytes = 0;
        return held;
    }

    @Override public void close() {
        budget.release(bytes + rowBytes);
        bytes = rowBytes = 0;
    }
}
