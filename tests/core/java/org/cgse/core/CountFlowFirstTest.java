// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Preserve the FIRST acceptable word, even if an accidental rejection would
 * rotate to a second assembly whose own production proof cannot start. */
public final class CountFlowFirstTest {
    private static GraphRecipe<String> grow(String id, String ore, long out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("T", 1),
                new GraphRecipe.Slot<>(ore, 1)), Map.of("T", out));
    }

    private static void run(String mode) throws Exception {
        var field = CapturedFlowWitness.class.getDeclaredField("assembly");
        field.setAccessible(true);
        var list = List.of(grow("first", "A", 2), grow("second", "B", 3));
        var stock = Map.of("T", 2L, "A", 1L, "B", 1L);
        var counts = Map.of("first", BigInteger.ONE, "second", BigInteger.ONE);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("first", 1), new PlanStep.Batch("second", 1)));
        boolean plain = mode.startsWith("plain");
        int paid = 0, missed = 0, early = 0, firstLoss = -1, repeated = 0;
        for (int cap = plain ? 1_000_000 : 16_384; cap <= (plain ? 1_000_000 : 17_408); cap++) {
            var budget = new PlanningBudget(0, cap, 1_000_000, 0, 64L << 20,
                    () -> false, System::nanoTime, !mode.endsWith("old"));
            try (var flow = new CapturedFlowWitness<>(list, counts, "T", 5, stock,
                    Set.of(), Map.of(), false, true, budget, GraphMode.FULL,
                    mode.contains("walk") ? word : null, false, false)) {
                GraphPlan<?> paidFirst = null;
                boolean done, retried = false;
                do {
                    var current = (AllocationSearch.Candidate<?>) field.get(flow);
                    done = flow.step();
                    if (current == null) continue;
                    if (paidFirst == null) paidFirst = current.plan;
                    else if (current.plan != paidFirst) retried = true;
                } while (!done);
                if (paidFirst == null) {
                    if (flow.result() != null) throw new AssertionError("unchecked publication");
                    early++;
                    continue;
                }
                paid++;
                if (retried) repeated++;
                if (paidFirst.netProductionVerified() || !paidFirst.feasible() ||
                        !paidFirst.patternTimesExact().equals(counts) ||
                        !paidFirst.initialExact().equals(Map.of("T", BigInteger.TWO, "A", BigInteger.ONE, "B", BigInteger.ONE)))
                    throw new AssertionError("wrong source bill");
                PlanVerifier.verify(paidFirst);
                if (flow.result() == null) {
                    if (++missed == 1) {
                        firstLoss = cap;
                        System.out.println("first loss " + mode + " budget=" + cap + " work=" + budget.searchWork() +
                                " remaining=" + budget.remainingWork() + " rejected=" + flow.orderRejected() + " retried=" + retried);
                    }
                } else {
                    if (flow.orderRejected() || !flow.result().feasible()) throw new AssertionError("rejected returned plan");
                    PlanVerifier.verify(flow.result());
                }
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
        System.out.println(mode + " unpaid=" + early + " paid=" + paid + " missed=" + missed +
                " first=" + firstLoss + " retried=" + repeated);
        if (paid == 0 || missed != 0) throw new AssertionError("force proof was dropped");
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = "plain plainold plainwalk plainwalkold sweep sweepold sweepwalk sweepwalkold".split(" ");
        for (String mode : args) run(mode);
    }
}
