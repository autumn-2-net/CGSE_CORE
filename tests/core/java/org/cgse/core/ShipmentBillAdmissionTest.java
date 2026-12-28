// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.function.LongSupplier;

/** A completed physical invoice still needs a funded handoff to the owner. */
public final class ShipmentBillAdmissionTest {
    private static final class Clock implements LongSupplier {
        SeriesBatchAllocation<String> series;
        boolean expired;

        @Override public long getAsLong() {
            if (!expired && series != null) {
                var assembly = series.assembly();
                expired = assembly != null && PlanRetention.preview(assembly.plan);
            }
            return expired ? 1_000_001 : 1;
        }
    }

    private static void run(boolean limit) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 8; i++) {
            String part = "w" + i;
            stock.put(part, 1L);
            for (String raw : List.of("a", "b")) {
                String id = part + raw;
                recipes.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(part, 1, 0),
                        new GraphRecipe.Slot<>(raw, 1, 1)), Map.of("L", 1L, "R", 1L)));
            }
        }
        stock.put("a", 4L);
        stock.put("b", 4L);
        recipes.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("L", 8, 0),
                new GraphRecipe.Slot<>("R", 8, 1)), Map.of("T", 1L)));
        var clock = new Clock();
        var budget = new PlanningBudget(limit ? 1 : 0, 180_000, 180_000, 8192, 128L << 20, () -> false, clock);
        var series = new SeriesBatchAllocation<>(new GraphCompiler<>(recipes), "T", 1, stock,
                Map.of("a", 1L), Set.of(), true, false, budget, clock.getAsLong());
        clock.series = series;
        series.allowBill();
        try {
            try {
                while (!series.step()) { }
            } catch (PlanningBudget.Exhausted denied) {
                if (!limit || denied.limit() != PlanningBudget.Limit.TIMEOUT) throw denied;
            }
            if (limit && !clock.expired) throw new AssertionError("missed admission checkpoint");
            if (series.directBill()) {
                // A limit may retain an already funded invoice. The same
                // owner operation must work on normal and interrupted exits.
                if (!PlanRetention.unitBill(series.result()) ||
                        !series.result().seeds().equals(Map.of("a", 1L)))
                    throw new AssertionError("incorrect payment or reserve");
                long bytes = series.takeWitnessBytes();
                if (bytes <= 0) throw new AssertionError("no witness charge");
                budget.release(bytes);
            } else if (!limit || series.result() != null) {
                throw new AssertionError("exposed a partial invoice");
            }
        } finally {
            series.close();
            series.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("unbalanced release");
        }
    }

    public static void main(String[] args) {
        run(false);
        run(true);
        System.out.println("ShipmentBillAdmissionTest PASS");
    }
}
