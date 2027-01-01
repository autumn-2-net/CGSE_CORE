// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;

/**
 * Encode a fixed vector in original column order. The owner keeps its vector
 * immutable through completion and folds the word against its own bindings.
 * A dropped encoding says nothing about the feasibility of these counts.
 */
final class CountProgram<K> implements AutoCloseable {

    private final List<GraphRecipe<K>> recipes;
    private final BigInteger[] counts;
    private final PlanningBudget budget;
    private int[] columns;
    private List<PlanStep> children;
    private PlanStep program;
    private int bit = -1, cursor, active;
    private long leaves, memory;
    private boolean indexed;

    CountProgram(List<GraphRecipe<K>> recipes, BigInteger[] counts, PlanningBudget budget) {
        if (counts.length != recipes.size()) throw new IllegalArgumentException("Incomplete counts");
        this.recipes = recipes;
        this.counts = counts;
        this.budget = budget;
        long bytes = 2048L + 4L * counts.length;
        if (budget.tryReserve(bytes)) {
            memory = bytes;
            columns = new int[counts.length];
        }
    }

    boolean step() {
        if (!available()) return true;
        if (!indexed) {
            if (cursor < counts.length) {
                budget.charge(1);
                var n = ExactAmounts.of(counts[cursor]);
                if (n.signum() != 0) {
                    columns[active++] = cursor;
                    bit = Math.max(bit, n.bitLength() - 1);
                    leaves += n.bitCount();
                }
                cursor++;
                return false;
            }
            // A set bit contributes one batch. Each bit plane can introduce
            // one sequence with a child array and a doubling opcode.
            budget.charge(1);
            long planes = bit + 1L;
            if (leaves > Long.MAX_VALUE / 128L - planes || !grow(128L * (leaves + planes))) {
                close();
                return true;
            }
            indexed = true;
            if (active == 0) program = new PlanStep.Sequence(List.of());
        }
        if (bit < 0) return true;
        if (children == null) {
            children = new ArrayList<>();
            // Consecutive empty planes double one body, without changing
            // execution order or crossing a physical batch boundary.
            if (program instanceof PlanStep.Repeat repeat && repeat.times() <= Long.MAX_VALUE / 2)
                children.add(new PlanStep.Repeat(repeat.body(), repeat.times() * 2));
            else if (program != null) children.add(new PlanStep.Repeat(program, 2));
            cursor = 0;
        }
        if (cursor < active) {
            budget.charge(1);
            int column = columns[cursor++];
            if (counts[column].testBit(bit)) children.add(new PlanStep.Batch(recipes.get(column).id(), 1));
            return false;
        }
        budget.charge(1);
        program = children.size() == 1 ? children.get(0) : FrozenPlanSteps.owned(children);
        children = null;
        return --bit < 0;
    }

    private boolean grow(long bytes) {
        if (!budget.tryReserve(bytes)) return false;
        memory += bytes;
        return true;
    }

    PlanStep program() { return program; }
    boolean available() { return memory != 0; }

    @Override
    public void close() {
        columns = null;
        children = null;
        budget.release(memory);
        memory = 0;
    }
}
