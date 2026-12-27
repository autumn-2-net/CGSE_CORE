// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Stop a catalyst loop exactly at its last funded stock lookup. */
public final class CountPeriodReceiptTest {
    private static final class Stock extends LinkedHashMap<String, Long> {
        private final PlanningBudget b;
        long lookup;
        Stock(PlanningBudget b) { this.b = b; }
        @Override public Long getOrDefault(Object key, Long fallback) {
            lookup = b.searchWork();
            return super.getOrDefault(key, fallback);
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control paid partial reversecontrol reverse reversepartial".split(" ") : args) sample(mode);
        System.out.println("CountPeriodReceiptTest PASS");
    }

    private static void sample(String mode) {
        boolean reverse = mode.contains("reverse");
        long body = run(reverse, 0, false);
        if (!mode.contains("control")) {
            boolean partial = mode.contains("partial");
            run(reverse, body - (partial ? 1 : 0), partial);
        }
    }

    private static long run(boolean reverse, long granted, boolean partial) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        var stock = new Stock(b);
        stock.put("cold", 1L);
        stock.put("ore", 32L);
        var roast = new GraphRecipe<>("roast", "roast", List.of(new GraphRecipe.Slot<>("cold", 1),
                new GraphRecipe.Slot<>("ore", 1)), Map.of("hot", 1L, "plate", 1L));
        var cool = new GraphRecipe<>("cool", "cool", List.of(new GraphRecipe.Slot<>("hot", 1)), Map.of("cold", 1L));
        var recipes = reverse ? List.of(cool, roast) : List.of(roast, cool);
        var n = BigInteger.valueOf(32);
        try (var m = new CountScheduleInput<>(recipes, List.of("cold", "hot", "ore", "plate"), stock,
                Set.of(), b, Map.of("plate", n));
             var probe = new CountPeriodSchedule<>(m, new BigInteger[]{n, n}, b)) {
            long checking = 0;
            try {
                while (!probe.step()) {
                    if (checking == 0 && probe.checkingOrder()) {
                        if (granted > 0) b.charge(b.remainingWork() - granted);
                        checking = b.searchWork();
                    }
                }
            } catch (PlanningBudget.Exhausted exhausted) {
                if (!partial) throw new AssertionError("last lookup=" + stock.lookup + " cutoff=" + b.searchWork(), exhausted);
            }
            System.out.println("granted=" + granted + " checking=" + checking + " last=" + stock.lookup +
                    " spent=" + b.searchWork() + " reason=" + probe.reason());
            if (partial) {
                if (probe.witness() != null || probe.fold() != null) throw new AssertionError("unchecked period");
                return 0;
            }
            if (checking == 0 || stock.lookup <= checking || probe.witness() == null || probe.fold() == null)
                throw new AssertionError("no funded loop " + probe.reason());
            if (!PlanVerifier.initial(probe.witness(), Map.of("roast", roast, "cool", cool),
                    "plate", 32, Map.of("cold", 1L)).equals(stock)) throw new AssertionError("incorrect catalyst or ore");
            return stock.lookup - checking;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
