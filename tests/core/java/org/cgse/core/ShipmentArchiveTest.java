// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** A co-product improvement in one source view cannot revoke another paid word. */
public final class ShipmentArchiveTest {
    private static GraphRecipe<String> make(String name, String piece, String raw, long left) {
        var products = new LinkedHashMap<String, Long>();
        products.put("q" + piece, 1L);
        products.put("L", left);
        products.put("R", 3 - left);
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>("w" + piece, 1, 0),
                new GraphRecipe.Slot<>(raw, 1, 1)), products);
    }

    private static List<GraphRecipe<String>> catalog(boolean reverse, int extra) {
        var rows = new ArrayList<>(List.of(make("r0", "1", "B", 1), make("r1", "1", "A", 2),
                make("r2", "0", "B", 2), make("r3", "0", "A", 1)));
        if (reverse) Collections.reverse(rows);
        rows.add(new GraphRecipe<>("r4", "r4", List.of(new GraphRecipe.Slot<>("L", 3, 0),
                new GraphRecipe.Slot<>("R", 3, 1), new GraphRecipe.Slot<>("q0", 1, 2),
                new GraphRecipe.Slot<>("q1", 1, 3)), Map.of("T", 1L)));
        for (int i = 0; i < extra; ++i)
            rows.add(new GraphRecipe<>("spare" + i, "spare" + i,
                    List.of(new GraphRecipe.Slot<>("ore", 1, 0)), Map.of("part" + i, 1L)));
        return rows;
    }

    private static boolean verify(GraphPlan<String> plan, Map<String, Long> stock) {
        var paid = plan.status().executable() ? plan : plan.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
        for (var e : plan.initialExact().entrySet()) {
            var gap = e.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L)));
            if (!gap.max(BigInteger.ZERO).equals(plan.missingExact().getOrDefault(e.getKey(), BigInteger.ZERO)))
                throw new AssertionError("Incorrect debit " + e);
        }
        return plan.missingExact().equals(Map.of("A", BigInteger.ONE));
    }

    private static void trial(boolean reverse, int extra, boolean funded, boolean preview) {
        var stock = Map.of("w0", 1L, "w1", 1L, "A", funded ? 2L : 1L);
        var budget = new PlanningBudget(0, 180_000, 180_000, 8192, 16L << 20, () -> false, System::nanoTime);
        var compiler = new GraphCompiler<>(catalog(reverse, extra));
        // The two workpieces force one firing of each kind. To meet
        // both quotas they must both use A or both use B.
        var work = new GraphPlanningWork<>(compiler, "T", 1, stock, Set.of(), Map.of(), false, true, budget,
                GraphMode.FULL).missingPreview(preview);
        boolean seen = false;
        long revision = 0;
        try {
            boolean done;
            do {
                done = work.step();
                var snapshot = work.latest();
                if (revision == snapshot.revision()) continue;
                revision = snapshot.revision();
                if (funded && snapshot.status().originalInfeasible()) throw new AssertionError("False stock proof");
                var plan = snapshot.plan();
                if (plan == null) {
                    if (seen) throw new AssertionError("Publication lost");
                    continue;
                }
                if (!preview && !plan.status().executable()) throw new AssertionError("Unexpected preview");
                boolean has = verify(plan, stock);
                for (var other : plan.alternatives()) has |= verify(other, stock);
                if (seen && !has && !plan.status().executable()) throw new AssertionError("Paid unit dropped by a local trial");
                seen |= has;
            } while (!done);
            var plan = work.result();
            if (funded != plan.status().executable()) throw new AssertionError(plan.status());
            if (!funded && preview && !seen) throw new AssertionError("Unit purchase not recovered");
        } finally {
            work.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Outstanding shipment charge");
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true))
            for (int spare : new int[]{0, 14})
                for (boolean funded : List.of(false, true))
                    for (boolean preview : List.of(false, true)) trial(reverse, spare, funded, preview);
        System.out.println("ShipmentArchiveTest PASS");
    }
}
