// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** A partially built strategy cannot keep or spend another strategy's lease. */
public final class PlanningLeaseTransferTest {
    private static final long PARENT = 1L << 20;
    private static final GraphRecipe<String> RULE = new GraphRecipe<>("make", "binding",
            List.of(new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L));
    private static final GraphCompiler<String> COMPILER = new GraphCompiler<>(List.of(RULE));
    private static final GraphPlan<String> BILL = new GraphPlan<>("T", 1, false,
            new PlanStep.Batch("make", 1), Map.of("make", RULE), Map.of("R", 1L),
            Map.of(), Map.of("R", 1L), PlanningStatus.refill(false), 0, 0);

    public static void main(String[] args) throws Exception {
        for (boolean prices : List.of(false, true)) {
            for (int cut = 1; ; cut++) {
                int[] checks = {0};
                int stop = cut;
                var global = new PlanningMemory(2 * PARENT);
                var budget = new PlanningBudget(0, 200_000, () -> ++checks[0] == stop).memory(global);
                budget.reserve(PARENT);
                boolean cancelled = false;
                try {
                    var child = prices
                            ? new TerminalPriceProof<>(COMPILER, BILL, Map.of(), Map.of(), Set.of(), budget)
                            : new BalancedFlow<>(COMPILER, null, null, "T", 1, Map.of(), Set.of(), true, budget);
                    child.close();
                    child.close();
                } catch (CancellationException expected) {
                    cancelled = true;
                }
                if (cancelled != (checks[0] >= stop)) throw new AssertionError("Cancellation swallowed");
                checkOwner(budget, global);
                if (!cancelled) break;
            }
        }

        // Sweep the local and global caps independently across an external input.
        for (boolean globalLimit : List.of(false, true)) {
            boolean funded = false;
            for (int room = 0; room <= 16_384; room += 16) {
                var global = new PlanningMemory(PARENT + (globalLimit ? room : 16_384L));
                var budget = new PlanningBudget(0, 200_000, PARENT + (globalLimit ? 16_384L : room),
                        () -> false, System::nanoTime).memory(global);
                budget.reserve(PARENT);
                var child = new AllocationSearch<>(COMPILER, "T", 1, Map.of(), Set.of("R"), Map.of(),
                        false, true, Set.of(), budget, System.nanoTime());
                try {
                    while (!child.step()) {}
                    var plan = child.result();
                    funded = plan != null && plan.status().executable();
                } finally {
                    child.discard();
                    child.discard();
                }
                checkOwner(budget, global);
                if (funded) break;
            }
            if (!funded) throw new AssertionError("External input did not fund the recipe");
        }
        System.out.println("PlanningLeaseTransferTest PASS");
    }

    private static void checkOwner(PlanningBudget budget, PlanningMemory global) {
        if (budget.reservedBytes() != PARENT || global.used() != PARENT)
            throw new AssertionError("Changed parent lease: local=" + (budget.reservedBytes() - PARENT) +
                    ", global=" + (global.used() - PARENT));
        budget.release(PARENT);
        budget.closeMemory();
    }
}
