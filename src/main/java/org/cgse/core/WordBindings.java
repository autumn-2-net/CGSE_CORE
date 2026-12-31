// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Iterator;
import java.util.Set;

/**
 * One binding visit at a time, even on a very wide sequence. The stack
 * contains only siblings of active ancestors. Repeated subwords are read
 * once by identity, and a zero repeat cannot introduce a binding.
 */
final class WordBindings {
    private final ArrayDeque<Iterator<PlanStep>> siblings = new ArrayDeque<>();
    private final Set<PlanStep> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private PlanStep next;
    private long edges, deferred;

    WordBindings(PlanStep root) { next = root; }

    boolean hasNext() { return next != null; }
    int nodes() { return seen.size(); }
    PlanStep.Batch nextBatch() { return next instanceof PlanStep.Batch batch ? batch : null; }

    private long outgoing() {
        if (next == null || next instanceof PlanStep.Batch || seen.contains(next)) return 0;
        if (next instanceof PlanStep.Repeat repeat) return repeat.times() == 0 ? 0 : 1;
        return ((PlanStep.Sequence) next).children().size();
    }

    // The word already owns all its children. Reserve the unvisited leaves
    // as well as the links even though this traversal needs no wide deque.
    long pendingNodes() { return nodes() + (next == null ? 0L : 1L); }
    long pendingEdges() { return edges + outgoing(); }
    long pendingLeaves() { return deferred + outgoing(); }

    PlanStep.Batch visit(PlanningBudget budget) {
        budget.check();
        var current = next;
        PlanStep.Batch binding = null;
        if (seen.add(current)) {
            if (current instanceof PlanStep.Repeat repeat) {
                if (repeat.times() > 0) {
                    edges++;
                    next = repeat.body();
                    return null;
                }
            } else if (current instanceof PlanStep.Sequence sequence) {
                var children = sequence.children();
                if (!children.isEmpty()) {
                    edges += children.size();
                    deferred += children.size();
                    siblings.push(children.iterator());
                }
            } else binding = (PlanStep.Batch) current;
        }
        var frame = siblings.peek();
        if (frame == null) next = null;
        else {
            budget.check();
            next = frame.next();
            deferred--;
            if (!frame.hasNext()) siblings.pop();
        }
        return binding;
    }
}
