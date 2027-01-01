// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicLong;

public final class PreparedCatalogDeadlineTest {
    private static PlanningBudget current() {
        return new PlanningBudget(0,100_000, () -> false);
    }

    private static PlanningBudget exhausted() {
        var budget = new PlanningBudget(0, 1, 1, 0, 1, () -> false, System::nanoTime);
        budget.charge(1);
        budget.compilationCharge(1);
        budget.enableAlgorithmMetrics();
        return budget;
    }

    private static void chargedToBuilder() throws Exception {
        var rows = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 64; i++) rows.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("T", 1L)));
        var table = new PreparedCatalog<>(rows, Map.of());
        var paused = current();
        var first = table.build(paused);
        if (first.resume(null).finished() || paused.compilationWork() == 0 || paused.cacheAccessWork() == 0)
            throw new AssertionError("A cold lookup and the real compilation need separate accounts");
        long work = paused.compilationWork();
        // A one-step visit must admit the cursor before the lookup spends part of that visit.
        try (var scheduler = new PlanningScheduler(1, 1, 1, Long.MAX_VALUE)) {
            var cold = new PlanningBudget(0, 1, 1000, 0, 1L << 20, () -> false, System::nanoTime);
            var product = scheduler.submit(table.build(cold), cold).get(5, TimeUnit.SECONDS);
            if (product.catalog().size() != rows.size() || cold.cacheAccessWork() == 0 ||
                    cold.compilationWork() == 0 || cold.searchWork() != 0 || cold.cachePreparationWork() != 0)
                throw new AssertionError("Cold build lost accounting");
            long service = paused.serviceTicks();
            if (!first.resume(null).finished() || first.result() != product || paused.compilationWork() != work ||
                    paused.serviceTicks() - service != PlanningBudget.Operation.SCAN.ticks)
                throw new AssertionError("A paused builder must borrow the published product");
            for (boolean separate : new boolean[]{false, true}) {
                var builder = exhausted();
                var admission = separate ? exhausted() : builder;
                var build = table.build(builder);
                if (builder.cacheAccessWork() != 0) throw new AssertionError("Charged before admission");
                var hit = scheduler.submit(build, admission).get(5, TimeUnit.SECONDS);
                var worker = builder.algorithmMetrics().algorithms().get("runtime.worker");
                if (hit != product || worker == null || worker.auxiliaryTicks() != PlanningBudget.Operation.SCAN.ticks ||
                        builder.cacheAccessWork() != 1 || builder.cachePreparationWork() != 0 ||
                        builder.compilationWork() != 1 || builder.searchWork() != 1 || builder.peakBytes() != 0 ||
                        separate && admission.cacheManagementWork() != 0)
                    throw new AssertionError("Wrong account on prepared hit, separate=" + separate);
            }
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length == 0) {
            chargedToBuilder();
            args = new String[]{"cold","build","warm"};
        }
        for (String sample : args) {
            var rule = new GraphRecipe<>("r","r",List.of(new GraphRecipe.Slot<>("A",1)), Map.of("T",1L));
            var table = new PreparedCatalog<>(List.of(rule), Map.of());
            try (var scheduler = new PlanningScheduler(1,1,64,10_000_000L)) {
                if (!sample.equals("cold")) scheduler.submit(table.build(current()),current()).get(5,TimeUnit.SECONDS);
                var clock = new AtomicLong(1);
                var expired = new PlanningBudget(1,100_000,1L<<20, () -> false, clock::get);
                expired.start();
                clock.addAndGet(1_000_000L);
                var build = sample.equals("build") ? expired : current();
                var owner = sample.equals("build") ? current() : expired;
                try {
                    scheduler.submit(table.build(build), owner).get(5,TimeUnit.SECONDS);
                    throw new AssertionError("ignored expired " + sample + " budget");
                } catch (ExecutionException failed) {
                    if (!(failed.getCause() instanceof PlanningBudget.Exhausted stop) ||
                            stop.limit() != PlanningStatus.Stop.TIMEOUT) throw failed;
                    System.out.println(sample + " TIMEOUT");
                }
            }
        }
    }
}
