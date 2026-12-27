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
    public static void main(String[] args) throws Exception {
        if (args.length == 0) args = new String[]{"cold","build","warm"};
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
                            stop.limit() != PlanningBudget.Limit.TIMEOUT) throw failed;
                    System.out.println(sample + " TIMEOUT");
                }
            }
        }
    }
}
