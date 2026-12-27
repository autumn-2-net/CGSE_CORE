// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** An already settled FULL child is authoritative even if the capture owner is interrupted. */
public final class CapturedSettledStatusTest {
    private static Object read(Object instance, String member) throws ReflectiveOperationException {
        var field = instance.getClass().getDeclaredField(member);
        field.setAccessible(true);
        return field.get(instance);
    }

    private static CapturedRecipe.Input<String> input(String key) {
        return new CapturedRecipe.Input<>(1, List.of(
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false)));
    }

    @SuppressWarnings("unchecked")
    private static boolean trial(boolean next, boolean paid, GraphMode mode,
                                 PlanningBudget.Limit stop) throws Exception {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20,
                () -> false, System::nanoTime, next);
        var r = new CapturedRecipe<>(List.of(input("raw")), List.of(
                new CapturedRecipe.Amount<>("goal", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", r)), true);
        var stock = paid ? Map.of("raw", 2L) : Map.<String, Long>of();
        try (var owner = catalog.begin("goal", 2, stock, false, true, b)
                .graphMode(mode).catalysts(CatalystPolicy.MINIMAL)) {
            GraphPlanningWork<String> child;
            do {
                if (owner.step()) throw new AssertionError("no canonical graph " + b.diagnostics());
                child = (GraphPlanningWork<String>) read(owner, "solving");
            } while (child == null);
            if (!owner.coverage().complete() || (boolean) read(owner, "allocationView") ||
                    read(owner, "symbolic") != null) throw new AssertionError("wrong capture");
            // Let the real child finish on its own account. The parent's next turn has not run.
            while (!child.step()) { }
            var original = child.result();
            long before = b.nodes();
            if (stop == null) while (!owner.step()) { }
            else owner.limited(new PlanningBudget.Exhausted(stop));
            var receipt = owner.result();
            var answer = receipt.plan();
            boolean same = answer.result() == original.result() &&
                    Objects.equals(answer.seedOptimality(), original.seedOptimality());
            if (answer.feasible() != paid || !answer.initial().equals(Map.of("raw", 2L)) ||
                    !answer.missing().equals(paid ? Map.of() : Map.of("raw", 2L)) ||
                    !answer.patternTimes().equals(original.patternTimes()) ||
                    !answer.patternTimesExact().values().stream().reduce(java.math.BigInteger.ZERO,
                            java.math.BigInteger::add).equals(java.math.BigInteger.TWO))
                throw new AssertionError("wrong execution or invoice");
            PlanVerifier.verify(paid ? answer : answer.fundedForVerification());
            if (!receipt.coverage().complete() || owner.originalProofComplete() != (!paid && mode == GraphMode.FULL))
                throw new AssertionError("scope mismatch");
            if (mode == GraphMode.ACYCLIC && (answer.seedOptimality() != null ||
                    (paid ? answer.result() != GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL : !answer.conditionalPreview())))
                throw new AssertionError("restricted proof escaped");
            if (stop != null && b.nodes() != before) throw new AssertionError("charged after cut");
            if (owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT)) != receipt)
                throw new AssertionError("receipt replaced");
            return same;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("workspace leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        int changed = 0;
        for (boolean next : new boolean[]{false, true})
            for (boolean paid : new boolean[]{true, false})
                for (var mode : GraphMode.values())
                    for (var stop : new PlanningBudget.Limit[]{null, PlanningBudget.Limit.SEARCH_LIMIT,
                            PlanningBudget.Limit.MEMORY_LIMIT, PlanningBudget.Limit.TIMEOUT})
                        if (!trial(next, paid, mode, stop)) changed++;
        if (changed != 0) throw new AssertionError("paid child strength changed " + changed + " times");
    }
}
