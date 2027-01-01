// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.BitSet;

/** Select cut coordinates by component size and domain. Never eliminates a count. */
final class CountInterfaceSplit {
    private final BitSet[] graph;
    private final BitSet live;
    private final BigInteger[] lower, upper;
    final int[] cut;
    int removed;
    CountCutset.Parts parts;

    private int cursor, candidates, vertices;
    private long edges;
    private int best, degree, largest;
    private BigInteger width;
    private CountCutset scores;
    private Connections components;
    private enum Phase { SIZE, PARTS, CHOOSE, DONE }
    private Phase phase = Phase.SIZE;

    CountInterfaceSplit(BitSet[] graph, BitSet live, BigInteger[] lower, BigInteger[] upper) {
        this.graph = graph;
        this.live = live;
        this.lower = lower;
        this.upper = upper;
        cut = new int[graph.length];
    }

    boolean step(PlanningBudget budget) {
        do {
            switch (phase) {
                case SIZE -> size(budget);
                case PARTS -> {
                    if (scores != null) {
                        if (!scores.step(budget)) return false;
                        parts = scores.parts;
                    } else {
                        if (!components.step(budget)) return false;
                        parts = components.parts;
                        components = null;
                    }
                    phase = candidates == 0 || vertices < 3 ? Phase.DONE : Phase.CHOOSE;
                }
                case CHOOSE -> choose(budget);
                case DONE -> { return true; }
            }
        } while (budget.continueTurn());
        return phase == Phase.DONE;
    }

    private void size(PlanningBudget budget) {
        int id = live.nextSetBit(cursor);
        if (id >= 0) {
            budget.charge(1);
            cursor = id + 1;
            vertices++;
            edges += graph[id].cardinality();
            if (upper[id] != null) candidates++;
            return;
        }
        if (removed == 0 && edges == (long) vertices * (vertices - 1)) {
            phase = Phase.DONE;
            return;
        }
        // Compare two frontier walks per trial with one low-link sweep.
        // For sparse graphs the sweep also supplies the component partition.
        if (vertices >= 3 && 2L * candidates * vertices > 3L * vertices + edges)
            scores = new CountCutset(graph, live);
        else components = new Connections(-1);
        phase = Phase.PARTS;
        cursor = 0;
        best = degree = -1;
        largest = Integer.MAX_VALUE;
    }

    private void choose(PlanningBudget budget) {
        int id = live.nextSetBit(cursor);
        if (id < 0) {
            // Once split, another coordinate is useful only when the drop in
            // block width pays for traversing its whole domain.
            if (best < 0 || parts.count > 1 && width.add(BigInteger.ONE)
                    .multiply(BigInteger.valueOf(largest)).compareTo(BigInteger.valueOf(parts.largest)) >= 0) {
                phase = Phase.DONE;
                return;
            }
            live.clear(best);
            cut[removed++] = best;
            scores = null;
            parts = null;
            cursor = candidates = vertices = 0;
            edges = 0;
            phase = Phase.SIZE;
            return;
        }
        if (upper[id] == null) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            cursor = id + 1;
            return;
        }
        int after;
        if (scores == null) {
            if (components == null) components = new Connections(id);
            if (!components.step(budget)) return;
            after = components.parts.largest;
            components = null;
        } else after = scores.largestAfter(id);
        budget.charge(1);
        cursor = id + 1;
        int adjacent = graph[id].cardinality();
        BigInteger range = upper[id].subtract(lower[id]);
        if (after < largest || after == largest && (adjacent > degree ||
                adjacent == degree && range.compareTo(width) < 0)) {
            best = id;
            largest = after;
            degree = adjacent;
            width = range;
        }
    }

    /** Bitset traversal for few candidate deletions, without mutating the live graph. */
    private final class Connections {
        final CountCutset.Parts parts = new CountCutset.Parts(graph.length);
        private final BitSet unseen = (BitSet) live.clone(), pending = new BitSet();

        Connections(int skip) {
            if (skip >= 0) unseen.clear(skip);
        }

        boolean step(PlanningBudget budget) {
            do {
                if (pending.isEmpty()) {
                    int first = unseen.nextSetBit(0);
                    if (first < 0) return true;
                    pending.set(first);
                    parts.count++;
                }
                budget.charge(1);
                int id = pending.nextSetBit(0);
                pending.clear(id);
                unseen.clear(id);
                parts.include(id);
                pending.or(graph[id]);
                pending.and(unseen);
            } while (budget.continueTurn());
            return false;
        }
    }
}
