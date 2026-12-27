// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** Both orders have physical stock witnesses, independent of recipe registration order. */
public final class CapturedIdleTurnTest {
    private static final long MEMORY = 64L << 20;
    private static final long REPLAY = 2_000_000;

    private static Input<Integer> slot(int... pairs) {
        var choices = new ArrayList<Candidate<Integer>>();
        for (int i = 0; i < pairs.length; i += 2)
            choices.add(new Candidate<>(new Amount<>(pairs[i], pairs[i + 1]), null, false));
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    private static Input<Integer> tool(int... keys) {
        var choices = new ArrayList<Candidate<Integer>>();
        for (int key : keys) choices.add(new Candidate<>(new Amount<>(key, 1), key, false));
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<Integer> rule(String id, int output, List<Input<Integer>> inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                List.of(new Amount<>(output, 1)), true, false));
    }

    private static void run(List<CapturedCatalog.Entry<Integer>> rules, Map<Integer, Long> stock,
                            boolean preserve, long limit) {
        var order = new ArrayList<>(rules);
        for (int pass = 0; pass < 2; pass++) {
            var budget = new PlanningBudget(0, limit, limit, 8192, MEMORY, () -> false, System::nanoTime);
            var work = new CapturedCatalog<>(order).begin(0, 3, stock, preserve, true, budget);
            var problem = work.proofTarget(REPLAY, MEMORY);
            PlanRetention.solve(work, budget);
            var event = work.updates().latest();
            var plan = event.plan();
            if (event.originalInfeasible() || plan == null || !plan.feasible() || !plan.missingExact().isEmpty())
                throw new AssertionError("Lost a stock delivery at " + limit + ", pass " + pass + " " + budget.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            var proof = event.receipt().certificate(REPLAY, MEMORY);
            var checked = CapturedProof.verifyAgainst(proof, problem, REPLAY, MEMORY);
            if (!checked.anchored() || checked.evidence() != VERIFIED || checked.execution() != VERIFIED)
                throw new AssertionError("Unverified physical receipt " + checked);
            if (budget.reservedBytes() != 0 || budget.searchWork() > limit || budget.compilationWork() > limit)
                throw new AssertionError("Unbalanced account " + budget.metrics());
            Collections.reverse(order);
        }
    }

    public static void main(String[] args) {
        // One firing of pair(2x2,4x2), then two of pair(3,1).
        run(List.of(
                rule("convert", 1, List.of(slot(2,2, 3,2))),
                rule("turn", 4, List.of(slot(3,1, 4,2, 1,2))),
                rule("combine", 3, List.of(slot(4,2, 1,2, 2,1), slot(1,2, 2,2, 3,1))),
                rule("pair", 0, List.of(slot(2,2, 3,1, 4,2), slot(4,2, 1,1))),
                rule("other", 0, List.of(slot(3,2, 4,2, 1,1), slot(4,2, 1,2, 2,1)))),
                Map.of(1,3L, 2,2L, 3,2L, 4,2L, 5,1L), false, 1150);

        // Convert 3 to 2. Press 4 and two 3s into 1. Finish both 1s, then
        // assemble 2 and two 4s. The press and all three deliveries use tool 6.
        run(List.of(
                rule("convert", 2, List.of(slot(4,2, 3,1))),
                rule("press", 1, List.of(slot(3,2, 4,1), slot(3,2, 4,2), tool(6,5))),
                rule("other", 2, List.of(slot(4,2, 3,2), slot(4,2))),
                rule("finish", 0, List.of(slot(1,1), tool(6))),
                rule("assemble", 0, List.of(slot(2,1, 3,2, 4,1), slot(4,2, 1,1), tool(6)))),
                Map.of(1,1L, 3,3L, 4,3L, 6,1L), true, 3250);
    }
}
