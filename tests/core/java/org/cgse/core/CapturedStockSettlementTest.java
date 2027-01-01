// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** A provisional one-lot bill does not close the stock tier. Both examples
 * have short physical words, in either recipe registration order. */
public final class CapturedStockSettlementTest {
    private static final long MEMORY = 64L << 20;
    private static final long REPLAY = 2_000_000;

    private static Input<Integer> slot(int... pairs) {
        var choices = new ArrayList<Candidate<Integer>>();
        for (int i = 0; i < pairs.length; i += 2)
            choices.add(new Candidate<>(new Amount<>(pairs[i], pairs[i + 1]), null, false));
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<Integer> rule(String id, int output, List<Input<Integer>> inputs) {
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>(output, 1)), true, false);
        return new CapturedCatalog.Entry<>(id, id, recipe);
    }

    private static void run(List<CapturedCatalog.Entry<Integer>> rules, Map<Integer, Long> stock) {
        var order = new ArrayList<>(rules);
        for (int pass = 0; pass < 2; pass++) {
            var b = new PlanningBudget(0, 1500, 1500, 8192, MEMORY, () -> false, System::nanoTime);
            var work = new CapturedCatalog<>(order).begin(0, 3, stock, false, true, b);
            var problem = work.proofTarget(REPLAY, MEMORY);
            PlanRetention.solve(work, b);
            var event = work.latest();
            var plan = event.plan();
            if (event.status().originalInfeasible() || plan == null || !plan.status().executable() || !plan.missingExact().isEmpty())
                throw new AssertionError("Lost the stock delivery, order " + pass + " " + b.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            var proof = event.receipt().certificate(REPLAY, MEMORY);
            var checked = CapturedProof.verifyAgainst(proof, problem, REPLAY, MEMORY);
            if (!checked.anchored() || checked.evidence() != VERIFIED || checked.execution() != VERIFIED)
                throw new AssertionError("Unverified physical receipt " + checked);
            if (b.reservedBytes() != 0 || b.searchWork() > 1500 || b.compilationWork() > 1500)
                throw new AssertionError("Unbalanced account " + b.metrics());
            Collections.reverse(order);
        }
    }

    public static void main(String[] args) {
        // Convert one 1 and one 3 to two 4s. Pair them with 1 and 2,
        // respectively. The remaining two 2s and two 3s buy the third unit.
        run(List.of(
                rule("convert", 4, List.of(slot(1,1, 2,2, 3,1))),
                rule("combine", 3, List.of(slot(1,2, 2,2, 3,1), slot(4,2, 1,1, 2,1))),
                rule("recycle", 2, List.of(slot(3,1))),
                rule("alternative", 4, List.of(slot(2,1, 3,1), slot(4,2, 1,1))),
                rule("pair", 0, List.of(slot(1,1, 2,1), slot(4,1))),
                rule("batch", 0, List.of(slot(1,2, 2,2), slot(3,2, 4,1)))),
                Map.of(1,2L, 2,3L, 3,3L));
        // Fire the last recipe twice with (1, 3), then with (2+2, 4).
        run(List.of(
                rule("convert", 1, List.of(slot(4,1, 1,2))),
                rule("switch", 2, List.of(slot(4,1, 1,2))),
                rule("loop", 2, List.of(slot(1,1, 2,2, 3,1))),
                rule("combine", 1, List.of(slot(1,2, 2,2))),
                rule("batch", 0, List.of(slot(2,1), slot(3,2, 4,2))),
                rule("pair", 0, List.of(slot(1,1, 2,2), slot(3,1, 4,1, 1,1)))),
                Map.of(1,2L, 2,2L, 3,2L, 4,1L));
    }
}
