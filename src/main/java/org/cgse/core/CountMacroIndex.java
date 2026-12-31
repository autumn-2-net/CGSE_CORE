// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Stable incidence snapshot for one round of private seam contraction. */
final class CountMacroIndex<K> {
    final List<GraphRecipe<K>> order;
    final Map<K, Integer> producers = new HashMap<>();
    final Map<K, List<GraphRecipe<K>>> consumers = new HashMap<>();
    // Process internal stages before returning exits, preserving ties.
    final Map<Integer, List<GraphRecipe<K>>> ordered = new TreeMap<>();
    boolean mayReturnInputs;
    int aliases;

    private final Iterator<GraphRecipe<K>> source;
    private final Map<String, GraphRecipe<K>> target;
    private final boolean opening;
    private Unique<K> unique;
    private GraphRecipe<K> active;
    private Iterator<K> inputs, outputs;

    CountMacroIndex(Collection<GraphRecipe<K>> source, Map<String, GraphRecipe<K>> target,
                    Set<String> reserved, boolean opening) {
        this.source = source.iterator();
        this.target = target;
        this.opening = opening;
        unique = target != null && !opening ? new Unique<>(reserved) : null;
        order = new ArrayList<>(source.size());
    }

    private record Signature(int input, int output) {}

    private enum Alias { PENDING, ORIGINAL, DUPLICATE }

    private static final class Unique<K> {
        final Set<String> reserved;
        final CountPortGroups<K> labels = new CountPortGroups<>();
        final Set<Signature> signatures = new HashSet<>();
        private int input;

        Unique(Set<String> reserved) { this.reserved = reserved; }

        // Only the original pass filters aliases. Contraction must preserve
        // distinct lifts even when they happen to have equal endpoints.
        Alias check(GraphRecipe<K> row, PlanningBudget budget) {
            if (input == 0) {
                if (row.id().startsWith("@recovery/")) reserved.add(row.id());
                if (!row.isOrdinary()) return Alias.ORIGINAL;
                input = labels.label(row.inputs(), budget);
                if (input == 0 || budget.yieldRequested()) return Alias.PENDING;
            }
            int output = labels.label(row.outputs(), budget);
            if (output == 0) return Alias.PENDING;
            boolean fresh = signatures.add(new Signature(input, output));
            input = 0;
            return fresh ? Alias.ORIGINAL : Alias.DUPLICATE;
        }
    }

    boolean step(PlanningBudget budget) {
        do {
            if (active == null) {
                if (!source.hasNext()) {
                    unique = null;
                    return true;
                }
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                active = source.next();
            } else if (inputs == null) {
                if (unique != null) {
                    var result = unique.check(active, budget);
                    if (result == Alias.PENDING) return false;
                    if (result == Alias.DUPLICATE) {
                        aliases++;
                        active = null;
                        continue;
                    }
                }
                if (target != null) target.put(active.id(), active);
                order.add(active);
                mayReturnInputs |= active.hasInputReturns();
                int rank = opening ? 0 : active.outputs().size();
                ordered.computeIfAbsent(rank, ignored -> new ArrayList<>()).add(active);
                inputs = active.inputs().keySet().iterator();
                outputs = opening ? Collections.emptyIterator() : active.outputs().keySet().iterator();
            } else if (inputs.hasNext()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                consumers.computeIfAbsent(inputs.next(), ignored -> new ArrayList<>()).add(active);
            } else if (outputs.hasNext()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                producers.merge(outputs.next(), 1, Integer::sum);
            } else {
                active = null;
                inputs = outputs = null;
            }
        } while (budget.continueTurn());
        return false;
    }
}
