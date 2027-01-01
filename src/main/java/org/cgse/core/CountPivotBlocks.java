// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Iterative Kosaraju with an edge cursor on both walks. A pivot row may
 * cover the whole model. Publish reverse edges only after both walks finish. */
final class CountPivotBlocks {
    private final int[] pivot, stack, order, position, label;
    private final List<ExactLinearProgram.Constraint> rows;
    private final PlanningBudget budget;
    private final BitSet equalities, coupled, seen = new BitSet();
    private final List<int[]> blocks;
    private final List<List<Integer>> edges, reverse;
    private int column, first, depth, count, groups, reversed, scatter;
    private int member = -1, next;
    private Iterator<Integer> terms;
    private boolean returning;

    CountPivotBlocks(int[] pivot, List<ExactLinearProgram.Constraint> rows, PlanningBudget budget,
                     BitSet equalities, BitSet coupled, List<int[]> blocks) {
        this.pivot = pivot;
        this.rows = rows;
        this.budget = budget;
        this.equalities = equalities;
        this.coupled = coupled;
        this.blocks = blocks;
        int n = pivot.length;
        stack = new int[n];
        order = new int[n];
        position = new int[n];
        label = new int[n];
        edges = new ArrayList<>(Collections.nCopies(n, List.of()));
        reverse = new ArrayList<>(Collections.nCopies(n, List.of()));
    }

    List<List<Integer>> dependents() { return reverse; }

    private static void link(List<List<Integer>> graph, int from, int to) {
        if (graph.get(from).isEmpty()) graph.set(from, new ArrayList<>());
        graph.get(from).add(to);
    }

    boolean step() {
        while (column < pivot.length) {
            if (pivot[column] < 0) {
                column++;
                budget.wordOperations(0, 1);
            } else {
                if (terms == null) {
                    equalities.set(pivot[column]);
                    terms = rows.get(pivot[column]).terms().keySet().iterator();
                }
                budget.charge(1);
                int to = terms.next();
                if (to != column && pivot[to] >= 0) {
                    link(edges, column, to);
                    link(reverse, to, column);
                }
                if (!terms.hasNext()) { terms = null; column++; }
            }
            if (budget.yieldRequested()) return false;
        }
        if (!returning) {
            while (depth != 0 || first < pivot.length) {
                if (depth == 0) {
                    int v = first++;
                    if (pivot[v] >= 0 && !seen.get(v)) {
                        stack[depth++] = v;
                        seen.set(v);
                    }
                    budget.wordOperations(0, 1);
                } else {
                    int v = stack[depth - 1];
                    var adjacent = edges.get(v);
                    budget.charge(1);
                    if (position[v] < adjacent.size()) {
                        int k = adjacent.get(position[v]++);
                        if (!seen.get(k)) { seen.set(k); stack[depth++] = k; }
                    } else {
                        order[count++] = v;
                        depth--;
                    }
                }
                if (budget.yieldRequested()) return false;
            }
            returning = true;
        }
        // seen now means reachable and not yet assigned. Reuse position
        // for component sizes and then offsets, in discovery order.
        while (member >= 0 || depth != 0 || count != 0) {
            if (member >= 0) {
                budget.charge(1);
                int k = reverse.get(member).get(next++);
                if (seen.get(k)) { seen.clear(k); stack[depth++] = k; }
                if (next == reverse.get(member).size()) member = -1;
            } else if (depth != 0) {
                budget.charge(1);
                member = stack[--depth];
                label[member] = groups;
                position[groups - 1]++;
                next = 0;
                if (reverse.get(member).isEmpty()) member = -1;
            } else {
                budget.wordOperations(0, 1);
                int v = order[--count];
                if (seen.get(v)) {
                    seen.clear(v);
                    stack[depth++] = v;
                    position[groups++] = 0;
                }
            }
            if (budget.yieldRequested()) return false;
        }
        while (reversed < groups) {
            int i = groups - ++reversed;
            blocks.add(new int[position[i]]);
            position[i] = 0;
            budget.wordOperations(0, 1);
            if (budget.yieldRequested()) return false;
        }
        // Ascending scatter replaces a blocking sort of every SCC.
        while (scatter < pivot.length) {
            int v = scatter++;
            if (label[v] != 0) {
                int[] block = blocks.get(groups - label[v]);
                block[position[label[v] - 1]++] = v;
                if (block.length > 1) coupled.set(v);
            }
            budget.wordOperations(0, 1);
            if (budget.yieldRequested()) return false;
        }
        return true;
    }
}
