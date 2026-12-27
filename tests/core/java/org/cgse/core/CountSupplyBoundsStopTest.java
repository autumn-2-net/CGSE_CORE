// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Keep a completed original-inventory deficit when another price row times out. */
public final class CountSupplyBoundsStopTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"both", "one", "enough"} : args) run(mode);
    }

    private static void run(String mode) throws Exception {
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("raw", 1),
                new GraphRecipe.Slot<>("fuel", 1)), Map.of("part", 1L));
        Map<String, Long> stock = switch (mode) {
            case "enough" -> Map.of("raw", 1L, "fuel", 1L);
            case "one" -> Map.of("raw", 1L);
            default -> Map.of();
        };
        var slot = CountSupplySearch.class.getDeclaredField("floors");
        slot.setAccessible(true);
        int firstFloor = -1, firstVisible = -1;
        for (int grant = 0; grant <= 128 && firstVisible < 0; grant++) {
            var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
            var compiler = new GraphCompiler<>(List.of(make));
            try (var arm = new CountSupplySearch<>(compiler, "part", 1, stock, Set.of(), false, b, System.nanoTime())) {
                while (slot.get(arm) == null)
                    if (arm.step()) throw new AssertionError("No floor owner");
                var floors = (CountSupplyBounds) slot.get(arm);
                b.charge(b.remainingWork() - grant);
                try {
                    arm.step();
                } catch (PlanningBudget.Exhausted exhausted) {
                    if (exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw exhausted;
                }
                if (floors.blocked() && firstFloor < 0) firstFloor = grant;
                if (arm.blocked()) firstVisible = grant;
                if (arm.result() != null || arm.tight())
                    throw new AssertionError("A price proof cannot invent a physical bill");
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Supply owner leaked " + b.reservedBytes());
        }
        System.out.println(mode + " first_floor=" + firstFloor + " first_visible=" + firstVisible);
        if (firstFloor != firstVisible || (firstFloor < 0) != mode.equals("enough"))
            throw new AssertionError("A completed physical supply bound disappeared before the batch ended");
    }
}
