// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.function.LongSupplier;

/** Arithmetic failure at the owner checkpoint. Observe but never mutate child state. */
public final class GraphArithmeticReceiptTest {
    private static final class Clock implements LongSupplier {
        boolean armed, fired;
        @Override public long getAsLong() {
            if (armed && !fired) {
                fired = true;
                throw new ArithmeticException("owner accounting overflow after receipt");
            }
            return 0;
        }
    }

    private static Object read(Object owner, String name) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    private static GraphRecipe<String> make(String id, Map<String,Long> in, Map<String,Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e ->
                new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void check(boolean value, Object message) {
        if (!value) throw new AssertionError(message);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        var clock = new Clock();
        var b = new PlanningBudget(1000, 4_000_000, 64L << 20, () -> false, clock);
        boolean positive = mode.equals("bill") || mode.equals("restricted");
        var work = positive ?
                new GraphPlanningWork<>(new GraphCompiler<>(List.of(
                        make("make", Map.of("raw", 1L), Map.of("T", 1L, "reserve", 1L)))),
                        "T", 1, Map.of(), Set.of(), Map.of("reserve", 1L), true, true, b,
                        mode.equals("restricted") ? GraphMode.ACYCLIC : GraphMode.FULL)
                        .catalysts(CatalystPolicy.MINIMAL) :
                new GraphPlanningWork<>(new GraphCompiler<>(List.of(
                        make("grow", Map.of("A", 1000L, "raw", 1L), Map.of("A", 1001L)),
                        make("finish", Map.of("A", 1001L), Map.of("G", 1L)))),
                        "G", 1, Map.of(), false, false, b);
        try {
            GraphPlan<String> witness = null;
            if (positive) {
                while ((witness = (GraphPlan<String>)read(work, "positiveRefillVerified")) == null)
                    check(!work.step(), "fixture missed positive receipt");
                PlanVerifier.verify(witness.fundedForVerification());
            } else if (!mode.equals("empty")) {
                while (read(work, "missingExpansion") == null) check(!work.step(), "fixture missed refill");
                check(work.originalProofComplete(), "fixture missed inventory proof");
                if (mode.equals("handoff")) {
                    var child = (MissingMaterialExpansion<String>)read(work, "missingExpansion");
                    while (!child.step()) {}
                    witness = child.result();
                    check(witness != null && !witness.missingExact().isEmpty(), "fixture missing handoff");
                    PlanVerifier.verify(witness.fundedForVerification());
                }
            }
            clock.armed = true;
            while (!work.step()) {}
            var plan = work.result();
            check(clock.fired, "clock not reached");
            check(work.domainStop() == null, "arithmetic relabelled resource exhaustion");
            if (witness != null) {
                check(!plan.feasible() && plan.missingExact().equals(witness.missingExact()) &&
                        plan.patternTimesExact().equals(witness.patternTimesExact()), "lost bill " + plan.result());
                PlanVerifier.verify(plan.fundedForVerification());
                if (positive) check(plan.conditionalPreview() && !work.originalProofComplete(), "scope promotion");
            } else if (mode.equals("proof")) {
                check(plan.result() == GraphPlan.Result.INFEASIBLE && work.originalProofComplete() &&
                        plan.missingExact().isEmpty() && b.failureDetail().contains("PROVEN_INFEASIBLE"),
                        "lost proof " + plan.result());
            } else check(plan.result() == GraphPlan.Result.AMOUNT_LIMIT && !work.originalProofComplete(), "invented proof");
        } finally { work.close(); }
        check(b.reservedBytes() == 0L, "memory leaked");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"empty", "proof", "handoff", "bill", "restricted"};
        for (var test : args) run(test);
    }
}
