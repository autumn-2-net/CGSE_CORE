// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Compare suspended FULL owner's public receipt with its just-published child. No fields are mutated. */
public final class CapturedPaidScopeEqualityTest {
    static Object read(Object target, String key) throws ReflectiveOperationException {
        var f = target.getClass().getDeclaredField(key);
        f.setAccessible(true);
        return f.get(target);
    }
    static CapturedRecipe.Input<String> input(String key, long n) {
        return new CapturedRecipe.Input<>(n, List.of(
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1), null, false)));
    }
    @SuppressWarnings("unchecked")
    static void check(String name) throws Exception {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20,
                () -> false, System::nanoTime, name.endsWith("Next"));
        var make = new CapturedRecipe<>(List.of(input("S", 8), input("R", 1)), List.of(
                new CapturedRecipe.Amount<>("T", 1), new CapturedRecipe.Amount<>("S", 8)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", make)), true);
        var limit = name.startsWith("memory") ? PlanningBudget.Limit.MEMORY_LIMIT :
                    name.startsWith("timeout") ? PlanningBudget.Limit.TIMEOUT : PlanningBudget.Limit.SEARCH_LIMIT;
        try (var w = catalog.begin("T", 1, Map.of("R", 1L, "S", 8L), true, true, b)
                .graphMode(GraphMode.FULL).catalysts(CatalystPolicy.MINIMAL)) {
            while (true) {
                if (w.step()) throw new AssertionError("Did not suspend during verified seed optimization: " + b.diagnostics());
                var child = (GraphPlanningWork<String>) read(w, "solving");
                if (child == null || read(child, "seedOptimization") == null) continue;
                if (!w.coverage().complete() || (boolean) read(w,"allocationView") || read(w,"symbolic") != null)
                    throw new AssertionError("not FULL");
                if (name.startsWith("control")) while (!w.step()) { }
                else w.limited(new PlanningBudget.Exhausted(limit));
                var paid = child.result();
                var out = w.result().plan();
                PlanVerifier.verify(paid);
                PlanVerifier.verify(out);
                if (!paid.feasible() || !out.feasible() || !paid.initialExact().equals(out.initialExact()) ||
                        !paid.seeds().equals(out.seeds()) || !Objects.equals(paid.seedOptimality(), out.seedOptimality()) ||
                        paid.result() != out.result()) throw new AssertionError("same complete domain lost paid status");
                return;
            }
        }
    }
    public static void main(String[] args) throws Exception {
        for (var mode : args.length == 0 ? new String[]{"control", "controlNext", "search", "searchNext",
                "timeout", "timeoutNext", "memory", "memoryNext"} : args) check(mode);
    }
}
