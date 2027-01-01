// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.BitSet;

/** Iterative low links on the live primal graph. Edges and postorder pops can yield. */
final class CountCutset {
    /** Component labels are one-based. Zero means fixed or on the cut. */
    static final class Parts {
        final int[] label, sizes;
        int count, largest;

        Parts(int n) {
            label = new int[n];
            sizes = new int[n];
        }

        void include(int id) {
            label[id] = count;
            largest = Math.max(largest, ++sizes[count - 1]);
        }
    }

    private final BitSet[] graph;
    private final BitSet live;
    private final int[] discovered, low, size, detached, largest, parent, cursor;
    final Parts parts;
    private int clock, node = -1, root = -1, largestPart, second;
    private int scan;
    private boolean scoring, done;

    CountCutset(BitSet[] graph, BitSet live) {
        this.graph = graph;
        this.live = live;
        int n = graph.length;
        parts = new Parts(n);
        discovered = new int[n];
        low = new int[n];
        size = new int[n];
        detached = new int[n];
        largest = new int[n];
        parent = new int[n];
        cursor = new int[n];
    }

    int largestAfter(int id) {
        if (!done) throw new IllegalStateException("Incomplete cut scores");
        return parts.label[id] == 0 ? -1 : largest[id];
    }

    boolean step(PlanningBudget budget) {
        if (done) return true;
        do {
            if (scoring) {
                int id = live.nextSetBit(scan);
                if (id < 0) return done = true;
                budget.charge(1);
                scan = id + 1;
                int part = parts.label[id];
                int remainder = parts.sizes[part - 1] - 1 - detached[id];
                int outside = part == largestPart ? second : parts.largest;
                largest[id] = Math.max(Math.max(largest[id], remainder), outside);
            } else if (node >= 0) {
                budget.charge(1);
                visit();
            } else {
                root = live.nextSetBit(root + 1);
                if (root < 0) {
                    scoring = true;
                } else if (discovered[root] == 0) {
                    parts.count++;
                    parent[root] = -1;
                    node = root;
                } else {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                }
            }
        } while (budget.continueTurn());
        return false;
    }

    private void visit() {
        if (discovered[node] == 0) {
            discovered[node] = low[node] = ++clock;
            parts.include(node);
            size[node] = 1;
            return;
        }
        int next = graph[node].nextSetBit(cursor[node]);
        if (next >= 0) {
            cursor[node] = next + 1;
            if (!live.get(next) || next == parent[node]) return;
            if (discovered[next] == 0) {
                parent[next] = node;
                node = next;
            } else low[node] = Math.min(low[node], discovered[next]);
            return;
        }
        int up = parent[node];
        if (up < 0) {
            int previous = largestPart == 0 ? 0 : parts.sizes[largestPart - 1];
            if (size[node] > previous) {
                second = previous;
                largestPart = parts.count;
            } else second = Math.max(second, size[node]);
        } else {
            size[up] += size[node];
            low[up] = Math.min(low[up], low[node]);
            if (low[node] >= discovered[up]) {
                detached[up] += size[node];
                largest[up] = Math.max(largest[up], size[node]);
            }
        }
        node = up;
    }
}
