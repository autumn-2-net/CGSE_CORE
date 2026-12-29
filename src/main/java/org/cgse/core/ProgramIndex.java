// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Shared, read-only screen for proposed word edits. A miss only retires
 * an edit. It makes no claim about production feasibility or proofs. */
final class ProgramIndex<K> implements AutoCloseable {
    private static final class Frame {
        final PlanStep step;
        int next;
        Frame(PlanStep step) { this.step = step; }
    }
    private final Deque<Frame> stack = new ArrayDeque<>();
    private final Set<PlanStep> seen = Collections.newSetFromMap(new IdentityHashMap<>());
    private final Set<String> producers = new HashSet<>();
    private final Set<K> consumed = new HashSet<>();
    private final PlanningBudget budget;
    private final GraphPlan<K> plan;
    private GraphRecipe<K> recipe;
    private Iterator<Map.Entry<K, Long>> ports;
    private boolean debit, fresh, split, feedback, trim, repeated, internalBill, adjacent;
    private long size, memory;

    ProgramIndex(GraphPlan<K> plan, PlanningBudget budget) {
        this.plan = plan;
        this.budget = budget;
        stack.push(new Frame(plan.steps()));
    }

    boolean step() {
        if (stack.isEmpty() && ports == null) return true;
        do {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (ports != null) {
                if (ports.hasNext()) {
                    var port = ports.next();
                    var key = port.getKey();
                    if (debit) consumed.add(key);
                    else if (port.getValue() > recipe.inputs().getOrDefault(key, 0L)) {
                        if (consumed.contains(key)) feedback = true;
                        else fresh = true;
                        internalBill |= plan.missingExact().containsKey(key);
                    }
                } else if (!debit) {
                    // For a positive output never debited earlier the reverse
                    // demand is at least this entire batch's net gain (by
                    // induction from the end). A run of such batches cannot
                    // be shortened by the reverse flow rule.
                    trim |= !fresh && !recipe.batchSensitiveInputs();
                    ports = recipe.inputs().entrySet().iterator();
                    debit = true;
                } else ports = null;
                continue;
            }
            var frame = stack.peek();
            if (frame == null) return true;
            if (frame.step instanceof PlanStep.Batch batch) {
                stack.pop();
                recipe = plan.recipes().get(batch.recipe());
                if (recipe == null) return true;
                if (!reserve(96L + 56L * recipe.inputs().size())) return false;
                split |= !producers.add(batch.recipe());
                ports = recipe.outputs().entrySet().iterator();
                debit = fresh = false;
                size++;
            } else if (frame.step instanceof PlanStep.Repeat repeat) {
                stack.pop();
                repeated |= repeat.times() > 1;
                if (repeat.times() > 0 && !descend(repeat.body())) return false;
                size++;
            } else {
                var children = ((PlanStep.Sequence) frame.step).children();
                if (frame.next == children.size()) {
                    stack.pop();
                    size++;
                } else {
                    var item = children.get(frame.next++);
                    adjacent |= frame.next > 1 && item instanceof PlanStep.Batch
                            && children.get(frame.next - 2) instanceof PlanStep.Batch;
                    if (!descend(item)) return false;
                }
            }
        } while (budget.continueTurn());
        return false;
    }

    private boolean descend(PlanStep step) {
        if (!(step instanceof PlanStep.Batch) && !seen.add(step)) {
            split = true;
            return true;
        }
        if (!reserve(80)) return false;
        stack.push(new Frame(step));
        return true;
    }

    private boolean reserve(long bytes) {
        if (!budget.tryReserveSpare(bytes)) {
            aborted = true;
            return false;
        }
        memory += bytes;
        return true;
    }

    private boolean aborted;
    boolean stopped() { return aborted; }
    boolean factor() { return split; }
    boolean trim() { return trim && adjacent; }
    boolean order() { return feedback && (internalBill || split || repeated); }
    long size() { return size; }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
