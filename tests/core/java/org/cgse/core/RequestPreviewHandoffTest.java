// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;

/** Completed refill witnesses survive owner limits without promoting restricted proofs. */
public final class RequestPreviewHandoffTest {
    private static int checks;

    public static void main(String[] args) {
        for (var limit : List.of(PlanningBudget.Limit.SEARCH_LIMIT, PlanningBudget.Limit.MEMORY_LIMIT, PlanningBudget.Limit.TIMEOUT)) {
            for (boolean bounded : List.of(false, true)) {
                var b = budget();
                var request = request(5, false, bounded, b);
                try {
                while (request.latest().plan() == null) {
                    boolean done = request.advance(null);
                    check(!done || request.latest().plan() != null, "no refill in committed order");
                }
                check(request.latest().plan().missing().equals(Map.of("raw", 10L)), "No verified refill");
                    var exhausted = new PlanningBudget.Exhausted(limit);
                    try {
                        var retained = request.limited(exhausted);
                        check(retained.result() == (bounded ? GraphPlan.Result.INCOMPLETE_MODEL : GraphPlan.Result.MISSING_INPUT),
                                "Retained preview lost its capture coverage");
                        check(retained.amount() == 5 && retained.missing().equals(Map.of("raw", 10L)), "Completed refill was lost");
                        verify(retained);
                        check(!request.fallbackMode() && request.reuseCandidate() == null, "Preview gained fallback or feasibility provenance");
                    } catch (PlanningBudget.Exhausted failure) {
                        throw new AssertionError("Verified full-order refill was replaced by a resource failure", failure);
                    }
                } finally { request.close(); }
                check(b.reservedBytes() == 0, "Handoff leaked workspace");
            }
            // Only a feasible reduced quantity should replace a useful full-order
            // preview. An interrupted smaller conditional probe is inconclusive.
            var b = budget();
            var request = request(5, true, true, b);
            try {
                // Advance one turn behind a cold replica. It pays for a one-unit
                // probe after the full bill, without touching the test account.
                var probeBudget = budget();
                var probe = request(5, true, true, probeBudget);
                long first = -1;
                try {
                    while (!probe.advance(null)) {
                        check(!request.advance(null), "request settled before control");
                        var paid = request.latest().plan();
                        if (paid == null) continue;
                        check(paid.amount() == 5 && paid.missing().equals(Map.of("raw", 10L)), "probe displaced full receipt");
                        if (first == -1) first = b.nodes();
                    }
                    check(first >= 0 && b.nodes() > first, "no optional probe work after the full receipt");
                    check(probe.result().conditionalPreview() && probe.result().amount() == 5, "control lost its larger bill");
                } finally { probe.close(); }
                check(probeBudget.reservedBytes() == 0, "replica leaked workspace");
                var retained = request.limited(new PlanningBudget.Exhausted(limit));
                check(retained.amount() == 5 && retained.missing().equals(Map.of("raw", 10L)), "Smaller unfunded probe replaced full-order preview");
                check(retained.conditionalPreview() && !retained.feasible() && request.attempts().fallback() == null, "Retained refill lost its scope");
                verify(retained);
            } finally { request.close(); }
            check(b.reservedBytes() == 0, "Partial handoff leaked workspace");
        }
        System.out.println("RequestPreviewHandoffTest: assertions=" + checks);
    }

    private static void verify(GraphPlan<String> p) {
        check(!p.feasible(), "Unfunded preview became executable");
        check(p.patternTimes().equals(Map.of("make", p.amount())), "Supplied target replaced actual manufacturing");
        var funded = p.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
    }

    private static RequestPlanningWork<String> request(long amount, boolean craftLess, boolean bounded, PlanningBudget b) {
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 2)), Map.of("book", 1L));
        return new RequestPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "book", amount, Map.of(), Set.of(), null,
                false, craftLess, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, bounded, b, () -> false,
                report -> { throw new AssertionError("Unexpected fallback"); });
    }

    private static PlanningBudget budget() { return new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime); }
    private static void check(boolean ok, String message) { checks++; if (!ok) throw new AssertionError(message); }
}
