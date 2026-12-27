// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.atomic.AtomicReference;

/** Key probes and entry snapshots are individually atomic. A second read may see a new generation. */
public final class InventoryRevisionBoundaryTest {
    private static final class Inventory extends AbstractMap<String, Long> {
        private final Map<String, Long> after;
        private final AtomicReference<Map<String, Long>> current;
        Inventory(Map<String, Long> before, Map<String, Long> after) {
            this.after = after;
            current = new AtomicReference<>(before);
        }
        @Override public Long getOrDefault(Object key, Long fallback) {
            return current.getAndSet(after).getOrDefault(key, fallback);
        }
        @Override public Set<Entry<String, Long>> entrySet() {
            return current.get().entrySet();
        }
    }

    private static void overflow() {
        var before = Map.of("A", 1L, "revision", 1L);
        var after = Map.of("A", Long.MAX_VALUE, "revision", 2L);
        var extra = Map.of("A", 2L);
        var result = PlanningInventory.availability(new Inventory(before, after), extra);
        var actual = PlanningInventory.exactAmounts(result);
        System.out.println("merged=" + actual);
        var old = Map.of("A", BigInteger.valueOf(3), "revision", BigInteger.ONE);
        var updated = Map.of("A", BigInteger.valueOf(Long.MAX_VALUE).add(BigInteger.TWO), "revision", BigInteger.TWO);
        if (!actual.equals(old) && !actual.equals(updated))
            throw new AssertionError("availability merged with the wrong generation's overflow decision");
    }

    private static void target() {
        var before = Map.of("T", 1L, "A", 1L);
        var after = Map.of("T", 5L, "A", 5L);
        var b = new PlanningBudget(0,100_000, () -> false);
        var request = new RequestPlanningWork<>(new GraphCompiler<String>(List.of()), "T",1,
                new Inventory(before, after), Set.of("T"), null, false, false,
                "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, false, false, b, () -> false, report -> {});
        try {
            if (request.availability().containsKey("T")) throw new AssertionError("direct emission must hide own stock");
            var raw = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("A",1),null,false);
            var recipe = new CapturedRecipe<>(List.of(new CapturedRecipe.Input<>(1,List.of(raw))),
                    List.of(new CapturedRecipe.Amount<>("T",1)), false,false);
            var entry = new CapturedCatalog.Entry<>("r","r",recipe);
            request.capturedCatalog(new CapturedCatalog<>(List.of(entry)));
            var actual = request.availability();
            System.out.println("reattached=" + actual);
            if (!actual.equals(before) && !actual.equals(after))
                throw new AssertionError("restored target differs from the inventory generation");
        } finally {
            request.close();
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"overflow","target"};
        for (String test : args) switch (test) {
            case "overflow" -> overflow();
            case "target" -> target();
            default -> throw new IllegalArgumentException(test);
        }
    }
}
