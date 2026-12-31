// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Set;

/** Provenance follows each instance, even when two algorithms agree. */
public final class AlgorithmTraceTest {
    public static void main(String[] arguments) {
        var budget = new PlanningBudget(0, 1000, () -> false).disableAlgorithms(Set.of("disabled"));
        if (budget.algorithmEnabled("disabled") || !budget.algorithmEnabled("active")) throw new AssertionError();
        if (budget.algorithm("active") != null) throw new AssertionError("tracing must be opt-in");
        budget.enableAlgorithmMetrics();
        var q = new AnytimeQueue(budget);
        if (q.optional("ignored", "disabled") != null || q.select() != null)
            throw new AssertionError("disabled task registered");
        q.optional("x", "outer");
        var one = new String("same");
        var two = new String("same");
        var copy = new Object();
        try (var outer = q.select().begin()) {
            budget.attribute(one, budget.currentAlgorithmName());
            try (var inner = budget.algorithm("inner")) {
                budget.attribute(two, budget.currentAlgorithmName());
                budget.algorithmEvent(AlgorithmEvent.CANDIDATE);
            }
            if (!"outer".equals(budget.currentAlgorithmName())) throw new AssertionError();
        }
        budget.inherit(copy, two);
        if (!"inner".equals(budget.sourceOf(copy)) || !"outer".equals(budget.sourceOf(one))
                || budget.currentAlgorithmName() != null) throw new AssertionError("wrong candidate owner");
    }
}
