// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

public final class CapturedColdSourceTest {
    private static final long MEMORY = 64L << 20, REPLAY = 2_000_000;

    private static Input<Integer> input(int... choices) {
        var slots = new ArrayList<Candidate<Integer>>();
        for (int i = 0; i < choices.length; i += 2)
            slots.add(new Candidate<>(new Amount<>(choices[i], choices[i+1]), null, false));
        return new Input<>(1, slots, InputMode.INDIVISIBLE);
    }

    private static Input<Integer> tool(int key) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, 1), key, false)), InputMode.INDIVISIBLE);
    }

    @SafeVarargs
    private static CapturedCatalog.Entry<Integer> rule(String id, int product, Input<Integer>... inputs) {
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(List.of(inputs), List.of(new Amount<>(product, 1)), true, false));
    }

    private static void check(boolean condition, Object message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void run(List<CapturedCatalog.Entry<Integer>> entries, Map<Integer, Long> stock, long limit,
                            Map<Integer, BigInteger> credit) {
        for (boolean reverse : List.of(false, true)) {
            var domain = new ArrayList<>(entries);
            if (reverse) Collections.reverse(domain);
            var budget = new PlanningBudget(0, limit, limit, 8192, MEMORY, () -> false, System::nanoTime);
            var work = new CapturedCatalog<>(domain).begin(0, 2, stock, true, true, budget);
            var anchor = work.proofTarget(REPLAY, MEMORY);
            try { PlanRetention.solve(work, budget); }
            catch (PlanningBudget.Exhausted exhausted) { check(exhausted.limit() != null, exhausted); }
            check(budget.reservedBytes() == 0, budget.reservedBytes());
            var event = work.latest();
            var answer = event.plan();
            check(answer != null && answer.status().executable() == credit.isEmpty() && answer.missingExact().equals(credit),
                    "reverse=" + reverse + " " + budget.diagnostics());
            check(!credit.isEmpty() || !event.status().originalInfeasible(), "invalid stock refutation");
            var proof = event.receipt().certificate(REPLAY, MEMORY);
            var checked = CapturedProof.verifyAgainst(proof, anchor, REPLAY, MEMORY);
            check(checked.anchored() && checked.evidence() == VERIFIED &&
                    (credit.isEmpty() ? checked.execution() : checked.conditional()) == VERIFIED, checked);
        }
    }

    public static void main(String[] args) {
        var cold = rule("r2", 0, input(4,1), tool(5));
        // One 3 + 4 and two 3 make two units of 2. Spending two 1
        // with those intermediates delivers without the absent tool.
        run(List.of(rule("r0", 2, input(3,1, 4,1), input(4,1)),
                    rule("r1", 2, input(4,1, 3,1), input(3,1, 4,1)),
                    cold, rule("r3", 0, input(3,1, 4,2, 1,1), input(2,1))),
                Map.of(1,3L, 2,0L, 3,3L, 4,1L, 5,0L, 6,1L), 1500, Map.of());

        // A cold source remains in the full domain. It can become
        // usable from a real reserve, a separate producer, or credit.
        run(List.of(cold), Map.of(4,2L, 5,1L), 40000, Map.of());
        run(List.of(cold, rule("make", 5, input(1,1))), Map.of(1,1L, 4,2L), 40000, Map.of());
        run(List.of(cold), Map.of(4,2L), 40000, Map.of(5,BigInteger.ONE));
    }
}
