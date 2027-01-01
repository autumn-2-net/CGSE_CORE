// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.IdentityHashMap;
import java.util.Iterator;

/**
 * One binding visit at a time, even on a very wide sequence. The stack
 * contains only siblings of active ancestors. Even a zero repeat needs its
 * bindings for structural verification. Revisit a shared subword only if
 * a live occurrence follows a dormant one.
 */
final class WordBindings {
    private record Frame(Iterator<PlanStep> children, boolean live) {}
    private final ArrayDeque<Frame> siblings = new ArrayDeque<>();
    private final IdentityHashMap<PlanStep, Boolean> seen = new IdentityHashMap<>();
    private PlanStep next;
    private boolean live = true;
    private long edges, deferred;

    WordBindings(PlanStep root) { next = root; }

    boolean hasNext() { return next != null; }
    int nodes() { return seen.size(); }
    PlanStep.Batch nextBatch() { return next instanceof PlanStep.Batch batch ? batch : null; }

    private long outgoing() {
        if (next == null || next instanceof PlanStep.Batch) return 0;
        if (next instanceof PlanStep.Repeat) return 1;
        return ((PlanStep.Sequence) next).children().size();
    }

    private boolean visitRequired(Boolean previous) { return previous == null || live && !previous; }

    // The word already owns all its children. Reserve the unvisited leaves
    // as well as the links even though this traversal needs no wide deque.
    long pendingNodes() { return nodes() + (next == null ? 0L : 1L); }
    long pendingEdges() { return seen.containsKey(next) ? edges : edges + outgoing(); }
    long pendingLeaves() { return visitRequired(seen.get(next)) ? deferred + outgoing() : deferred; }

    PlanStep.Batch visit(PlanningBudget budget) {
        budget.charge(1);
        var current = next;
        PlanStep.Batch binding = null;
        Boolean previous = seen.get(current);
        if (visitRequired(previous)) {
            seen.put(current, live);
            if (current instanceof PlanStep.Repeat repeat) {
                if (previous == null) edges++;
                live &= repeat.times() > 0;
                next = repeat.body();
                return null;
            } else if (current instanceof PlanStep.Sequence sequence) {
                var children = sequence.children();
                if (!children.isEmpty()) {
                    if (previous == null) edges += children.size();
                    deferred += children.size();
                    siblings.push(new Frame(children.iterator(), live));
                }
            } else {
                var batch = (PlanStep.Batch) current;
                // Match a zero-run opcode for the caller's active index,
                // without rewriting the physical word.
                binding = live ? batch : new PlanStep.Batch(batch.recipe(), 0);
            }
        }
        var frame = siblings.peek();
        if (frame == null) next = null;
        else {
            budget.charge(1);
            live = frame.live();
            next = frame.children().next();
            deferred--;
            if (!frame.children().hasNext()) siblings.pop();
        }
        return binding;
    }
}
