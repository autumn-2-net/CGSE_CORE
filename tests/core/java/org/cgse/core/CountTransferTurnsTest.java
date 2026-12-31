// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Closed support can cross an order boundary without rebuilding any rows. */
public final class CountTransferTurnsTest {
    private enum Mode { EXACT, REVERSED, REORDERED_GOALS, REBOUND, FILTERED, CANCELLED }
    private static final int WIDTH = 96;
    private static final Map<String, Long> STOCK = PlanningInventory.snapshot(Map.of("p1", 1L, "tool", 1L));
    private static final Map<String, Long> EMPTY = PlanningInventory.snapshot(Map.of());

    public static void main(String[] args) {
        for (var mode : Mode.values()) run(mode);
    }

    private static GraphRecipe<String> source(int i) {
        return new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("p" + i, 1), new GraphRecipe.Slot<>("tool", 1)),
                Map.of("T", 1L, "tool", 1L));
    }

    private static Map<String, Long> goals(String a, String b) {
        var order = new LinkedHashMap<String, Long>();
        order.put(a, 1L);
        order.put(b, 1L);
        return PlanningInventory.snapshot(order);
    }

    private static void run(Mode mode) {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < WIDTH; i++) rows.add(source(i));
        var origin = new GraphCompiler<>(rows);
        if (mode == Mode.REVERSED) Collections.reverse(rows);
        if (mode == Mode.REBOUND) rows.set(WIDTH - 1, source(WIDTH - 1));
        // Seeing all ids via tool is insufficient when no producer of T
        // remains in the index. The destination cannot even reach tool.
        var destination = mode == Mode.FILTERED
                ? new GraphCompiler<>(rows, Map.of("tool", List.copyOf(rows))) : new GraphCompiler<>(rows);
        var oldGoals = mode == Mode.REORDERED_GOALS ? goals("tool", "extra") : EMPTY;
        var newGoals = mode == Mode.REORDERED_GOALS ? goals("extra", "tool") : EMPTY;
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 1L << 20, () -> false, System::nanoTime);
        try (var search = new IntegerCountSearch<>(origin, "T", 1, STOCK, oldGoals, Set.of(), Set.of(),
                    false, true, b, 0); var proofs = new OrderProofs<String>(null, b)) {
            check(search.prepare() && search.admitted(), "No scout");
            b.compilationCharge(b.remainingCompilationWork());
            long start = b.threadTicks();
            IntegerCountSearch.Handoff[] result = new IntegerCountSearch.Handoff[1];
            java.util.function.BooleanSupplier transfer = () -> {
                result[0] = search.joinFullSearch(destination, "T", 1, STOCK, newGoals,
                        Set.of(), Set.of(), false, true, b, 0, proofs);
                return result[0] != IntegerCountSearch.Handoff.PENDING;
            };
            for (int i = 0; ; i++) {
                long before = b.serviceTicks();
                boolean done = CountFrontierChecks.visit(b, 1, transfer);
                check(b.serviceTicks() - before <= 2L * PlanningBudget.WORK_SCALE, "Unsplit transfer");
                check(start == b.threadTicks() && b.cachePreparationWork() == 0, "Recompiled destination");
                if (done) break;
                check(proofs.model == null && i < 1_000, "Premature or stalled adoption");
                if (mode == Mode.CANCELLED) {
                    b.cancel();
                    try { transfer.getAsBoolean(); throw new AssertionError("Cancelled transfer resumed"); }
                    catch (CancellationException expected) { check(proofs.model == null, "Cancelled proof"); }
                    break;
                }
            }
            var expected = switch (mode) {
                case EXACT -> IntegerCountSearch.Handoff.TRANSFERRED;
                case REVERSED, REORDERED_GOALS -> IntegerCountSearch.Handoff.SHARED;
                case REBOUND, FILTERED -> IntegerCountSearch.Handoff.DECLINED;
                case CANCELLED -> IntegerCountSearch.Handoff.PENDING;
            };
            check(expected == result[0], mode + " returned " + result[0]);
            check((proofs.model != null) == (mode == Mode.EXACT || mode == Mode.REVERSED || mode == Mode.REORDERED_GOALS),
                    "Wrong proof owner");
            if (proofs.model != null) check(proofs.model.recipes.get(0).id().equals("r0"), "Renumbered live branch");
        }
        check(b.reservedBytes() == 0, "Retained source match");
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
