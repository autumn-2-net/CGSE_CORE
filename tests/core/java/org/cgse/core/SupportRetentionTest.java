// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The positive-only support search can finish physical replay inside an improvement slice. */
public final class SupportRetentionTest {
    private static void set(Object owner, String name, Object value) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(name); f.setAccessible(true); f.set(owner, value);
    }

    private static Object get(Object owner, String name) throws ReflectiveOperationException {
        var f = owner.getClass().getDeclaredField(name); f.setAccessible(true); return f.get(owner);
    }

    @SuppressWarnings("unchecked")
    private static void run(String mode) throws Exception {
        var b = new PlanningBudget(0, 10_000_000, 128L << 20, () -> false, System::nanoTime);
        var a = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("A",1)), Map.of("T",1L));
        var z = new GraphRecipe<>("b", "b", List.of(new GraphRecipe.Slot<>("B",1)), Map.of("T",1L));
        var recipes = List.of(a,z);
        var c = new GraphCompiler<>(recipes);
        var stock = Map.of("A",1L,"B",1L);
        var views = new GraphStockViewPortfolio<>(c,"T",2,stock,Set.of(),Map.of(),Set.of(),false,true,
                CatalystPolicy.MINIMAL,b,System.nanoTime());
        var pool = (GraphSupportNeighborhood<String>) get(views, "neighborhood");
        var owner = new GraphPlanningWork<>(c, "T", 2, stock, false, true, b);
        try {
            set(owner, "stockView", views);
            set(owner, "phase",19);
            for (int i=0; i<2; i++) {
                try (var compiling = c.beginStockView("T", Set.of(), Map.of("T",i), Set.of(), stock.keySet(), b)) {
                    while (!compiling.step()) {}
                    var g = compiling.result();
                    try (var solve = new GraphSolve<>(g, "T", 2, stock, Set.of(), Map.of(), false, true,
                            b, System.nanoTime(), CatalystPolicy.MINIMAL, stock)) {
                        while (!solve.step()) {}
                        if (solve.result().feasible()) throw new AssertionError("single route cannot pay for two");
                        pool.offer(g,solve.result());
                    }
                }
            }
            if (!pool.beginTurn(500_000)) throw new AssertionError("missed neighborhood");
            set(views,"jointActive",true);
            boolean rejected = mode.equals("rejected");
            boolean early = mode.equals("early");
            boolean cut = mode.equals("local");
            boolean deliver = mode.equals("delivery") || rejected || mode.equals("control");
            GraphPlan<String> actual;
            if (!early) {
                boolean done;
                do {
                    done = views.step();
                    if (b.diagnostics().contains("integer_counts_first@")) break;
                } while (!done);
                var search = (IntegerCountSearch<String>) get(pool,"search");
                var paid = search == null ? pool.result() : search.result();
                if (paid == null || !paid.feasible()) throw new AssertionError("no inner witness " + b.diagnostics());
                PlanVerifier.verify(paid);
                PlanVerifier.verifyRuntimeInventory(paid);
                if (cut) set(pool, "until",0L);
                if (cut || deliver) while (!done) done = views.step();
                if (rejected) views.feedback(CandidateFeedback.REJECTED);
            }
            if (cut || mode.equals("control")) actual = views.result();
            else {
                var limit = switch(mode) {
                    case "timeout" -> PlanningBudget.Limit.TIMEOUT;
                    case "memory" -> PlanningBudget.Limit.MEMORY_LIMIT;
                    default -> PlanningBudget.Limit.SEARCH_LIMIT;
                };
                actual = owner.limited(new PlanningBudget.Exhausted(limit));
            }
            System.out.println(mode + " spent=" + b.nodes() + " result=" + (actual == null ? "-" : actual.result()));
            if (early || rejected) {
                if (actual != null && actual.feasible()) throw new AssertionError("unaccepted source escaped");
            } else {
                if (actual == null || !actual.feasible() || !actual.initial().equals(stock) || actual.patternTimesExact().size() != 2)
                    throw new AssertionError("lost combined support");
                PlanVerifier.verify(actual);
                PlanVerifier.verifyRuntimeInventory(actual);
            }
        } finally { owner.close(); }
        if (b.reservedBytes()!=0) throw new AssertionError("support leak " + b.reservedBytes());
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"control", "early", "rejected", "local", "outer", "memory", "timeout", "delivery"} : args)
            run(mode);
    }
}
