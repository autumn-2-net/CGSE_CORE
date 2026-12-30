// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.cgse.core.CountAnytimeTest.check;

/** Publicly observable head-of-line blocking after an optional wave.
 * Each optional word has more firings than the physical stock. It cannot
 * serve the order. It also cannot disprove the ordinary one-batch plan. */
public final class CountResidentProgressTest {
    private static void exercise(int optional) {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(List.of(CountAnytimeTest.make("press", "blank", "plate")));
        int length = 4096;
        try (var owner = new IntegerCountSearch<>(compiler, "plate", 1, Map.of("blank", 1L), Map.of(),
                Set.of(), Set.of(), false, true, budget, 0, null, false)) {
            if (optional != 0) {
                var offers = new ArrayList<IntegerCountBranch<String>>();
                try {
                    for (int i = 0; i < optional; i++) {
                        String[] ids = new String[length + i];
                        Arrays.fill(ids, "press");
                        offers.add(CountAnytimeTest.proposal(owner, compiler, "plate", budget, ids));
                    }
                } catch (Throwable failure) {
                    offers.forEach(IntegerCountBranch::close);
                    throw failure;
                }
                // Each donor has paid for the sequence edges but has only
                // entered the first assembly operation. No private injection.
                check(!owner.dispatchWave(offers, null) && owner.confirmedPlan() == null, "unexpected donor result");
            }
            long start = budget.searchWork();
            // Even one of the long words needs >= length more material visits.
            // The sole ordinary solution must be able to publish before then.
            while (owner.confirmedPlan() == null && budget.searchWork() - start < length)
                if (owner.step()) break;
            var plan = owner.confirmedPlan();
            long spent = budget.searchWork() - start;
            System.out.println("offers=" + optional + " after=" + spent + " retained=" + budget.reservedBytes() +
                    " confirmed=" + (plan != null) + " infeasible=" + owner.confirmedInfeasible());
            check(plan != null && !owner.confirmedInfeasible(), "optional proposals prevented original-domain progress");
            check(plan.initial().equals(Map.of("blank", 1L)), "extra blank spent");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        check(budget.reservedBytes() == 0, "live optional proposal leaked on close");
    }

    public static void main(String[] args) {
        if (args.length == 0) for (int n : new int[]{0, 3, 4, 6}) exercise(n);
        else for (String n : args) exercise(Integer.parseInt(n));
    }
}
