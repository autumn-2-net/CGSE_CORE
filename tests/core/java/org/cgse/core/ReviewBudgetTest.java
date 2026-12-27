// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.*;
import java.util.function.BooleanSupplier;

/** Poll each cancellation source once per checkpoint, even when the
 * active continuation shares the request's cancellation boundary. */
public final class ReviewBudgetTest {
    private static final class Signal implements BooleanSupplier {
        int calls;
        @Override public boolean getAsBoolean() { calls++; return false; }
    }
    private static void test(String mode) throws Exception {
        var primary = new Signal();
        var extra = mode.endsWith("Same") ? primary : new Signal();
        var b = new PlanningBudget(0,1_000_000,primary);
        var recipe = new GraphRecipe<>("make","make",List.of(new GraphRecipe.Slot<>("raw",1)),Map.of("T",1L));
        var request = new RequestPlanningWork<>(new GraphCompiler<>(List.of(recipe)), "T",1,Map.of(),Set.of(),null,
                false,false,"REPORT_MISSING_ITEMS",CatalystPolicy.MINIMAL,true,false,b,extra,ignored -> {});
        try {
            request.limited(new PlanningBudget.Exhausted());
            var active = request.activeBudget();
            if (active == b) throw new AssertionError("no active attempt");
            Runnable check = () -> {
                int beforePrimary = primary.calls;
                int beforeExtra = extra.calls;
                active.checkpoint();
                if (primary.calls != beforePrimary+1 || extra.calls != beforeExtra+1)
                    throw new AssertionError(mode+" caller="+(primary.calls-beforePrimary)+" extra="+(extra.calls-beforeExtra));
            };
            if (mode.startsWith("direct")) { check.run(); return; }
            try (var scheduler = new PlanningScheduler(1,1,1,1_000_000L)) {
                var host = new PlanningScheduler.Work<Integer>() {
                    public PlanningBudget activeBudget() { return active; }
                    public boolean advance(PlanningScheduler.Slice slice) { check.run(); return true; }
                    public Integer result() { return 1; }
                };
                if (scheduler.submit(host,b).get(5,TimeUnit.SECONDS) != 1) throw new AssertionError("receipt");
            }
        } finally { request.close(); b.closeMemory(); }
    }
    public static void main(String[] args) throws Exception {
        for (var mode : args.length == 0 ? "direct directSame review reviewSame".split(" ") : args) test(mode);
    }
}
