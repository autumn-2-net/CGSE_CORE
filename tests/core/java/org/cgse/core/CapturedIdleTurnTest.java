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
        run(rules, stock, 3, preserve, limit);
    }

    private static void run(List<CapturedCatalog.Entry<Integer>> rules, Map<Integer, Long> stock,
                            int amount, boolean preserve, long limit) {
        run(rules, stock, amount, preserve, limit, MEMORY);
    }

    private static void run(List<CapturedCatalog.Entry<Integer>> rules, Map<Integer, Long> stock,
                            int amount, boolean preserve, long limit, long memory) {
        run(rules, stock, amount, preserve, limit, memory, limit);
    }

    private static void run(List<CapturedCatalog.Entry<Integer>> rules, Map<Integer, Long> stock,
                            int amount, boolean preserve, long limit, long memory, long compilation) {
        var order = new ArrayList<>(rules);
        for (int pass = 0; pass < 2; pass++) {
            var budget = new PlanningBudget(0, limit, compilation, 8192, memory, () -> false, System::nanoTime);
            var work = new CapturedCatalog<>(order).begin(0, amount, stock, preserve, true, budget);
            var problem = work.proofTarget(REPLAY, MEMORY);
            PlanRetention.solve(work, budget);
            var event = work.updates().latest();
            var plan = event.plan();
            if (event.status().originalInfeasible() || plan == null || !plan.status().executable() || !plan.missingExact().isEmpty())
                throw new AssertionError("Lost a stock delivery at " + limit + ", pass " + pass + " " + budget.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            var proof = event.receipt().certificate(REPLAY, MEMORY);
            var checked = CapturedProof.verifyAgainst(proof, problem, REPLAY, MEMORY);
            if (!checked.anchored() || checked.evidence() != VERIFIED || checked.execution() != VERIFIED)
                throw new AssertionError("Unverified physical receipt " + checked);
            if (budget.reservedBytes() != 0 || budget.peakBytes() > memory ||
                    budget.searchWork() > limit || budget.compilationWork() > compilation)
                throw new AssertionError("Unbalanced account " + budget.metrics());
            Collections.reverse(order);
        }
    }

    private static void borrowedSource() {
        // A -> G spends the last A. A -> 2A cannot replenish it once it
        // has been spent. An input from a terminal source can.
        var action = new GraphRecipe<>("finish#0", "finish", List.of(new GraphRecipe.Slot<>(1, 1)), Map.of(0, 1L));
        var plan = new GraphPlan<>(0, 1, true, new PlanStep.Batch("finish#0", 1), Map.of("finish#0", action),
                Map.of(1, 1L), Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
        for (int source : List.of(1, 2)) {
            var budget = new PlanningBudget(0, 10000, MEMORY, () -> false, System::nanoTime);
            var entry = new CapturedCatalog.Entry<>("grow", "grow", new CapturedRecipe<>(List.of(slot(source,1)),
                    List.of(new Amount<>(1,2)), true, false));
            try (var domain = entry.recipe().domain(budget)) {
                var fixed = domain.bind(java.math.BigInteger.ZERO, "grow#0", "grow");
                long live = budget.reservedBytes();
                try (var gate = new CapturedStartupVerification<>(List.of(entry), Map.of(1,List.of(0)), plan,
                        plan.initial(), java.util.Set.of(), budget, false, index -> fixed)) {
                    while (!gate.step()) {}
                    if (gate.accepted() != (source == 2)) throw new AssertionError(gate.reason());
                }
                if (budget.reservedBytes() != live) throw new AssertionError("borrowed ownership changed");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("leaked binding");
        }
    }

    public static void main(String[] args) {
        borrowedSource();
        // Either consume 4 and two 3s, returning 7, or use 5 and 1.
        // The latter is restartable from terminal 4. Its binding has
        // already been compiled during source discovery.
        run(List.of(
                rule("r0", 1, List.of(slot(4,2), slot(4,2))),
                rule("r1", 2, List.of(slot(5,1, 4,1))),
                rule("r2", 1, List.of(slot(5,1), tool(7))),
                rule("r3", 0, List.of(slot(4,1, 5,2, 1,1, 2,2), slot(1,2, 2,1, 3,2, 4,1), tool(7))),
                rule("r4", 0, List.of(slot(5,1, 1,1, 2,1, 3,1), slot(5,2, 1,1, 2,2)))),
                Map.of(1,1L, 3,2L, 4,3L, 5,1L, 7,1L), 1, true, 1510, MEMORY, 498);

        // Only keys 2, 3 and 4 can pay the final slots. Spend one 3
        // and two 4s, then one 3 and one 2 twice, returning 6 each time.
        run(List.of(
                rule("mix", 2, List.of(slot(3,1, 4,1), slot(4,1, 3,2))),
                rule("reduce", 2, List.of(slot(4,1, 3,2))),
                rule("press", 2, List.of(slot(4,1, 3,1), tool(5,6))),
                rule("finish", 0, List.of(slot(1,1, 2,2, 3,1), slot(4,2, 1,1, 2,1), tool(6)))),
                Map.of(2,2L, 3,3L, 4,2L, 6,1L), true, 1150);

        // An executable suffix needs exactly one more intermediate.
        // Convert one 4 and one 2 to 1, then use two 1s and two 2s
        // in separate firings, paying one 3 with each.
        run(List.of(
                rule("convert", 1, List.of(slot(4,1, 1,1, 2,1), slot(2,1))),
                rule("swap", 4, List.of(slot(1,1, 2,1, 3,2))),
                rule("mix", 4, List.of(slot(2,1, 3,1, 4,1), slot(1,1, 2,1))),
                rule("reduce", 2, List.of(slot(3,1, 4,1), slot(2,1))),
                rule("finish", 0, List.of(slot(1,2, 2,2), slot(2,2, 3,1, 4,1)))),
                Map.of(1,1L, 2,3L, 3,2L, 4,2L, 6,1L), 2, false, 1150);

        // Each slot has three payments, but both count the same two 1s.
        // Use the odd 3 and 4 with tool 6 to make another 2. Pair each
        // of the three 2s with two 3s, two 4s and two 1s respectively.
        var contested = List.of(
                rule("other", 1, List.of(slot(3,2, 4,1), slot(4,2, 3,1))),
                rule("convert", 2, List.of(slot(3,1), slot(4,1), tool(5,6))),
                rule("press", 1, List.of(slot(3,2, 4,2), slot(3,1, 4,1), tool(5))),
                rule("mold", 0, List.of(slot(1,2, 2,2, 3,1), slot(4,2, 1,2, 2,1), tool(5))),
                rule("finish", 0, List.of(slot(3,2, 4,2, 1,2), slot(1,2, 2,1))));
        var stock = Map.of(1,2L, 2,2L, 3,3L, 4,3L, 6,1L);
        run(contested, stock, true, 1150);

        // With a different order, unfinished count work gives its turn to
        // physical settlement. Dead search storage must not prevent the
        // completed word from passing startup checks in the same account.
        run(List.of(contested.get(4), contested.get(3), contested.get(1),
                contested.get(0), contested.get(2)), stock, 3, true, 2300, 128L << 10);

        // Convert the single 3 and both 1s into three 4s, then pair
        // every 4 with a 2. No 4 can pay a slot in the first firing.
        run(List.of(
                rule("other", 3, List.of(slot(1,1, 2,2), slot(4,2, 1,2))),
                rule("convert", 4, List.of(slot(3,1, 4,1, 1,1))),
                rule("finish", 0, List.of(slot(4,1, 1,2, 2,1), slot(4,1, 1,2, 2,2))),
                rule("mold", 0, List.of(slot(3,1), slot(4,1, 1,2, 2,2)))),
                Map.of(1,2L, 2,3L, 3,1L, 5,1L, 6,1L), false, 3250);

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
