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

    private static GraphRecipe<String> make(String id, Map<String,Long> in, Map<String,Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e ->
                new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private static void check(boolean value, Object message) {
        if (!value) throw new AssertionError(message);
    }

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
            if (!mode.equals("empty")) {
                while (mode.equals("proof") ? !work.latest().status().originalInfeasible() : work.latest().plan() == null)
                    check(!work.step(), "No observable receipt before termination in " + mode);
            }
            var snapshot = work.latest();
            var witness = snapshot.plan();
            if (witness != null) PlanVerifier.verify(witness.fundedForVerification());
            clock.armed = true;
            while (!work.step()) {}
            var plan = work.result();
            check(clock.fired, "clock not reached");
            check(!plan.status().stop().resourceLimit(), "arithmetic relabelled resource exhaustion");
            check(!snapshot.status().originalInfeasible() || work.originalProofComplete(), "Lost original proof");
            if (witness != null) {
                check(!plan.status().executable() && plan.missingExact().equals(witness.missingExact()) &&
                        plan.patternTimesExact().equals(witness.patternTimesExact()), "lost bill " + plan.status());
                PlanVerifier.verify(plan.fundedForVerification());
                if (mode.equals("restricted"))
                    check(plan.status().conditionalPreview() && !work.originalProofComplete(), "scope promotion");
            } else if (mode.equals("proof")) {
                check(plan.status().proof() == PlanningStatus.Proof.INFEASIBLE && work.originalProofComplete() &&
                        plan.missingExact().isEmpty() && b.failureDetail().contains("PROVEN_INFEASIBLE"),
                        "lost proof " + plan.status());
            } else check(plan.status().stop() == PlanningStatus.Stop.AMOUNT_LIMIT && !work.originalProofComplete(), "invented proof");
        } finally { work.close(); }
        check(b.reservedBytes() == 0L, "memory leaked");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"empty", "proof", "handoff", "bill", "restricted"};
        for (var test : args) run(test);
    }
}
