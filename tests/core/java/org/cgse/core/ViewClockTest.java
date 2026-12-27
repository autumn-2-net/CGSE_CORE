// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;

import static org.cgse.core.HistoricalCompilerFusionTest.recipe;

public final class ViewClockTest {
    private static void trace(boolean next, boolean alternative, ExecutorService second) throws Exception {
        var budget = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20,
                () -> false, System::nanoTime, next);
        var recipes = List.of(recipe("first", Map.of("ore", 1L), Map.of("C", 1L)),
                recipe("second", Map.of("ore", 1L), Map.of("C", 1L)));
        var compiler = new GraphCompiler<>(recipes);
        var measured = new PlanningBudget.Meter();
        try (var p = new GraphStockViewPortfolio<>(compiler, "C", 1, Map.of("ore", 1L),
                Set.of(), Map.of(), Set.of(), false, true, CatalystPolicy.STOCK, budget, 0)) {
            Callable<Boolean> visit = () -> {
                try (var ignored = measured.enter(budget)) { return p.step(); }
            };
            for (int i = 0; i < 5000; i++) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                boolean done = alternative && i % 2 == 0 ? second.submit(visit).get(5, TimeUnit.SECONDS) : visit.call();
                if (measured.search() != p.searchWork())
                    throw new AssertionError("step " + i + " expected " + measured.search() + " recorded " + p.searchWork());
                if (!done) continue;
                var result = p.result();
                if (result == null || !result.feasible()) throw new AssertionError("missing view proposal");
                PlanVerifier.verify(result);
                for (int q = 1; q <= 8; q++) {
                    try (var validation = measured.enter(budget)) { budget.operation(PlanningBudget.Operation.SCAN, 0); }
                    p.validationTicks(p.proposalView(), PlanningBudget.WORK_SCALE / 4);
                    if (p.searchWork() != measured.search()) throw new AssertionError("fractional validation debt");
                }
                return;
            }
            throw new AssertionError("stalled");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("retained views");
        }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (String mode : args.length == 0 ? new String[]{"next", "nextMoved", "old", "oldMoved"} : args)
                trace(mode.startsWith("next"), mode.endsWith("Moved"), worker);
        } finally { worker.shutdownNow(); }
    }
}
