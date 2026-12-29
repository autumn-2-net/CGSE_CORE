// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A proposal with the incumbent's exact multiplicities and a different
 * opening marking. No outcome excludes another ordering or count vector. */
final class IncumbentOrder<K> implements AutoCloseable {
    private GraphPlan<K> plan;
    private final PlanStep program;
    private final Map<String, GraphRecipe<K>> bindings;
    private final Map<K, BigInteger> opening, goals;
    private final Set<K> external;
    private final GraphMode mode;
    private final PlanningBudget budget;
    private PlanCountComputation indexing;
    private CountScheduleInput<K> input;
    private CountSchedule<K> schedule;
    private long bytes;

    /** The owner keeps the opening and goals unchanged through close. */
    IncumbentOrder(GraphPlan<K> plan, Map<K, BigInteger> opening, Map<K, BigInteger> goals,
                   Set<K> external, GraphMode mode, PlanningBudget budget) {
        this(plan.steps(), plan.recipes(), opening, goals, external, mode, budget);
        this.plan = plan;
    }

    IncumbentOrder(PlanStep program, Map<String, GraphRecipe<K>> bindings,
                   Map<K, BigInteger> opening, Map<K, BigInteger> goals, Set<K> external,
                   GraphMode mode, PlanningBudget budget) {
        this.program = program;
        this.bindings = bindings;
        this.opening = opening;
        this.goals = goals;
        this.external = external;
        this.mode = mode;
        this.budget = budget;
    }

    boolean step() {
        if (schedule != null) return schedule.step();
        var counts = plan == null ? null : plan.knownPatternTimes();
        if (counts == null) {
            if (indexing == null) indexing = new PlanCountComputation(program);
            if (!indexing.step(budget)) return !retain(indexing.indexBytes());
            if (plan != null) plan.retainCounts(indexing);
            counts = indexing.result();
        }
        indexing = null;
        // Repeating a single binding cannot change its prefix requirement.
        if (counts.size() < 2 || !retain(256L + 24L * bindings.size() + 128L * opening.size())) return true;
        input = CountScheduleInput.fixed(List.copyOf(bindings.values()), goals,
                PlanningInventory.exactSnapshot(opening), external, budget);
        if (input == null) return true;
        input.graphMode = mode;
        var vector = new BigInteger[input.recipes.size()];
        for (int i = 0; i < vector.length; i++) {
            budget.check();
            vector[i] = counts.getOrDefault(input.recipes.get(i).id(), BigInteger.ZERO);
        }
        if (!paysBalances(vector)) return true;
        schedule = new CountSchedule<>(input, vector, budget, true);
        return false;
    }

    // A runtime push might share configuration debits. The returned serial
    // word must remain funded even when every firing dispatches separately.
    // This check only declines a rearrangement, never a feasibility claim.
    private boolean paysBalances(BigInteger[] vector) {
        long scratch = 256L + 192L * input.keys.size();
        if (!budget.tryReserveSpare(scratch)) return false;
        try {
            var held = new HashMap<K, BigInteger>();
            for (int i = 0; i < vector.length; i++) {
                if (vector[i].signum() == 0) continue;
                var recipe = input.recipes.get(i);
                add(held, recipe.inputs(), vector[i].negate());
                add(held, recipe.outputs(), vector[i]);
            }
            for (K key : input.keys) {
                budget.check();
                if (external.contains(key)) continue;
                var end = opening.getOrDefault(key, BigInteger.ZERO).add(held.getOrDefault(key, BigInteger.ZERO));
                if (end.compareTo(input.goal(key)) < 0) return false;
            }
            return true;
        } finally {
            budget.release(scratch);
        }
    }

    private void add(Map<K, BigInteger> net, Map<K, Long> ports, BigInteger count) {
        for (var port : ports.entrySet()) {
            budget.operation(PlanningBudget.Operation.INTEGER, count.bitLength() + 64);
            net.merge(port.getKey(), count.multiply(BigInteger.valueOf(port.getValue())), BigInteger::add);
        }
    }

    private boolean retain(long required) {
        if (bytes >= required) return true;
        if (!budget.tryReserveSpare(required - bytes)) return false;
        bytes = required;
        return true;
    }

    PlanStep word() { return schedule == null ? null : schedule.witness(); }

    @Override public void close() {
        indexing = null;
        if (schedule != null) schedule.close();
        schedule = null;
        if (input != null) input.close();
        input = null;
        if (bytes != 0) budget.release(bytes);
        bytes = 0;
    }
}
