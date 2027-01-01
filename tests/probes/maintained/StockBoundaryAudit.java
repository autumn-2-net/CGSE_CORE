// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from StockBoundaryAudit-031994bcda6d. The original is archived in probes/java.
package org.cgse.core;

import java.util.*;

public final class StockBoundaryAudit {
    public static void main(String[] args) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 80; i++) {
            String id = "r" + i;
            recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("x" + (i + 1), 1)),
                    Map.of("x" + i, 1L)));
            stock.put("x" + (i + 1), 1L);
        }
        stock.put("x80", 100000L);
        var b = new PlanningBudget(0, Long.MAX_VALUE, 16L << 20, () -> false, System::nanoTime);
        try (var view = new GraphStockViewWork<>(new GraphCompiler<>(recipes), "x0", 1000,
                stock, Set.of(), Map.of(), Set.of(), true, true, new CatalystPolicy(4096, 64),
                b, System.nanoTime(), GraphStockViewWork.Variant.CANONICAL, () -> null)) {
            int steps = 0;
            while (!view.step()) if (++steps > 10_000_000) throw new AssertionError("Nontermination");
            var plan = view.result();
            if (plan == null || !plan.status().executable() || !plan.missingExact().isEmpty())
                throw new AssertionError("Premature stop before the last stocked leaf");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            var inputs = GraphFixtureRegression.summary(plan.steps(), plan.recipes(), new IdentityHashMap<>());
            for (var e : inputs.need().entrySet())
                if (e.getValue().longValueExact() > stock.getOrDefault(e.getKey(), 0L))
                    throw new AssertionError("Borrowed unavailable " + e.getKey());
            if (inputs.delta().get("x0").longValueExact() != 1000 || !inputs.need().containsKey("x80"))
                throw new AssertionError("Premature witness");
            view.close();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Stock view leaked");
    }
}
