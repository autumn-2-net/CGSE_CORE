// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Objects;

import static org.cgse.core.CapturedRecipe.*;

/** Recover integral copies from a tight divisible flow while preserving the paid route. */
public final class CapturedTightFaceTest {
    public static void main(String[] args) {
        // Every unit is consumed. The tight divisible flow may split one firing,
        // but there is a whole-copy assignment without any external materials.
        check(false, 130031, 0, new long[]{
                2198382, 0, 5457264, 0, 3530961, 1560372, 1040248, 141120, 218684, 1224920, 0, 0, 0
        }, new int[][]{
                {9, 16, 7415, 10, 36, 0, 6, 9, 0, 4, 28, 122616},
                {2, 27, 0, 6, 8, 130031, 8, 7, 0, 7, 19, 0, 1, 39, 0, 12, 25, 0},
                {6, 20, 0, 5, 12, 130031, 10, 49, 0},
                {0, 18, 118271, 7, 12, 11760, 2, 19, 0},
                {0, 26, 0, 6, 13, 0, 2, 24, 130031, 3, 31, 0},
                {0, 24, 2896, 4, 33, 0, 8, 4, 54671, 2, 24, 72464},
                {4, 21, 4653, 9, 12, 92190, 2, 18, 33188, 1, 29, 0}
        });

        // The normalized capacity 46 of key 0 cannot all be spent in multiples
        // of 15. Keep the previous small paid plan within the same budget.
        // The witness pays one. Eight is the prior quality bound, not an optimum.
        check(true, 11, 8, new long[]{417, 2059, 728, 184, 150, 1530, 728}, new int[][]{
                {3, 32, 2, 2, 56, 1, 5, 60, 6, 6, 56, 2},
                {1, 150, 8, 5, 226, 0, 0, 135, 3},
                {1, 150, 5, 5, 225, 3, 3, 120, 1, 4, 150, 1, 2, 210, 1},
                {3, 90, 0, 2, 154, 3, 5, 165, 3, 6, 154, 4, 0, 109, 0, 1, 110, 1}
        });
    }

    private static void check(boolean common, int amount, int maximum, long[] stock, int[][] slots) {
        // Each triple is a key, price and a witness count. Only key and price
        // enter the recipe, in their supplied order.
        int target = stock.length;
        var initial = new LinkedHashMap<Integer, Long>();
        for (int k = 0; k < target; k++) initial.put(k, stock[k]);
        var left = stock.clone();
        var inputs = new ArrayList<Input<Integer>>();
        for (int[] row : slots) {
            var choices = new ArrayList<Candidate<Integer>>();
            int total = 0;
            for (int j = 0; j < row.length; j += 3) {
                int key = row[j], cost = row[j + 1], count = row[j + 2];
                total += count;
                left[key] -= (long) cost * count;
                choices.add(new Candidate<>(new Amount<>(key, cost), null, false));
            }
            if (total != amount) throw new AssertionError("Invalid assignment");
            inputs.add(new Input<>(1, choices, InputMode.INDIVISIBLE));
        }
        for (int i = 0; i < target; i++) {
            long required = common && i == 1 ? 1 : 0;
            if (Math.max(0, -left[i]) != required) throw new AssertionError("Invalid supply witness");
        }
        var recipe = new CapturedRecipe<>(inputs, List.of(new Amount<>(target, 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("r", "r", recipe)));
        if (!common) run(catalog, initial, target, amount, false, maximum, 32768);
        run(catalog, initial, target, amount, common, maximum, 65536);
    }

    private static void run(CapturedCatalog<Integer> catalog, LinkedHashMap<Integer, Long> initial,
                            int target, int amount, boolean common, int maximum, int limit) {
        var budget = new PlanningBudget(0, limit, limit, 8192, 128L << 20, () -> false, System::nanoTime);
        budget.unitCompatibility(common ? (x, y) -> true : Objects::equals);
        try (var work = catalog.begin(target, amount, initial, false, true, budget)
                .graphMode(GraphMode.FULL).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (!PlanRetention.usable(plan)) throw new AssertionError("No usable result");
            var funded = plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var bill = plan.missingExact();
            if (bill.containsKey(target) || bill.size() > 1 ||
                    bill.values().stream().mapToLong(BigInteger::longValueExact).sum() > maximum ||
                    !common && (!plan.feasible() || work.latest().originalInfeasible()))
                throw new AssertionError("Lost whole-copy plan " + bill);
            var replay = CapturedProof.verifyAgainst(work.certificate(5_000_000, 64L << 20),
                    work.proofTarget(5_000_000, 64L << 20), 5_000_000, 64L << 20);
            var status = bill.isEmpty() ? replay.execution() : replay.conditional();
            if (!replay.anchored() || replay.witnessPresent() != bill.isEmpty() ||
                    replay.coverage() != CountProof.Verdict.VERIFIED || status != CountProof.Verdict.VERIFIED ||
                    !bill.isEmpty() && replay.evidence() != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Unverifiable evidence " + replay);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked matching state");
    }
}
