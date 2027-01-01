// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static java.math.BigInteger.ONE;
import static org.cgse.core.CapturedRecipe.*;

/** Four interlocked releases. Each release repays the cart used to load its lot. */
public final class CapturedCreditOrderTest {
    private static Input<String> slot(long n, String... keys) {
        return new Input<>(1, Arrays.stream(keys).map(k -> new Candidate<>(new Amount<>(k, n), null, false))
                .toList(), InputMode.INDIVISIBLE);
    }

    @SafeVarargs
    private static void add(List<CapturedCatalog.Entry<String>> rows, List<Input<String>> slots, Amount<String>... outputs) {
        String id = "r" + rows.size();
        rows.add(new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(slots, List.of(outputs), true, false)));
    }

    private static List<CapturedCatalog.Entry<String>> cycle(int width) {
        var rows = new ArrayList<CapturedCatalog.Entry<String>>();
        var assembly = new ArrayList<Input<String>>();
        var carts = new String[width];
        carts[0] = "left";
        carts[width - 1] = "right";
        for (int i = 1; i < width - 1; i++) carts[i] = "idle" + i;
        for (int i = 0; i < 4; i++) {
            boolean even = i % 2 == 0;
            long lot = even ? 1 : 2;
            add(rows, List.of(slot(1, even ? "R" : "B"), slot(1, carts)), new Amount<>("lot" + i, 1));
            add(rows, List.of(slot(lot, "lot" + i), slot(1, "ticket" + i)), new Amount<>("part" + i, 1),
                    new Amount<>("ticket" + ((i + 1) % 4), 1), new Amount<>(even ? "left" : "right", lot));
            assembly.add(slot(1, "part" + i));
        }
        add(rows, assembly, new Amount<>("kit", 1));
        add(rows, List.of(slot(1, "kit")), new Amount<>("T", 1));
        return rows;
    }

    // Debit before credit. Stages 0 and 2 borrow one left each, stages 1 and
    // 3 borrow two right each. Each turn thus pays exactly 2 R and 4 B.
    private static void check(int width, boolean shortRaw, GraphMode mode) {
        long orders = 11;
        var stock = Map.of("R", 2 * orders - (shortRaw ? 1 : 0), "B", 4 * orders,
                "ticket0", 1L, "left", 1L, "right", 2L);
        var catalog = new CapturedCatalog<>(cycle(width));
        var budget = new PlanningBudget(0, 50_000, 50_000, 8192, 32L << 20, () -> false, System::nanoTime);
        try (var work = catalog.begin("T", orders, stock, false, true, budget).graphMode(mode).conditionalPreviews(true)) {
            while (!work.step()) {}
            var plan = work.result().plan();
            if (mode == GraphMode.ACYCLIC) {
                if (plan.status().executable() || !plan.seeds().isEmpty()) throw new AssertionError("spent cyclic ticket");
                return;
            }
            if (plan.status().executable() == shortRaw || !plan.missingExact().equals(shortRaw ? Map.of("R", ONE) : Map.of()))
                throw new AssertionError("wrong payment " + plan.status() + " " + plan.missingExact());
            for (var e : plan.initialExact().entrySet()) {
                long given = stock.getOrDefault(e.getKey(), 0L) + (shortRaw && "R".equals(e.getKey()) ? 1 : 0);
                if (e.getValue().longValueExact() > given) throw new AssertionError("unavailable " + e);
            }
            var funded = plan.status().executable() ? plan : new GraphPlan<>("T", orders, false, plan.steps(), plan.recipes(),
                    plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("unreleased order");
        }
    }

    public static void main(String[] args) {
        check(2, false, GraphMode.FULL);
        check(3, true, GraphMode.FULL);
        // The funded right cart is last in a slot wider than a balance slice.
        check(69, false, GraphMode.FULL);
        check(2, false, GraphMode.ACYCLIC);
        System.out.println("CapturedCreditOrderTest PASS");
    }
}
