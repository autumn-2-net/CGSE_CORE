// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** A refused replacement must not leave an externally unfinished, internally settled trial. */
public final class FactoryBoundaryRelayTest {
    enum Kind { SAME, STOCK, SMALLER }
    static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }

    public static void main(String[] args) throws Exception {
        for (String config : List.of(
                "SAME false true",
                "STOCK false true",
                "SMALLER true true",
                "STOCK false false",
                "SMALLER false false")) {
            attempt(config.split(" "));
        }
    }

    private static void attempt(String[] args) {
        Kind kind = Kind.valueOf(args[0]);
        boolean next = Boolean.parseBoolean(args[1]);
        boolean inject = Boolean.parseBoolean(args[2]);
        var recipe = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("G", 1L));
        var compiler = new GraphCompiler<>(List.of(recipe));
        var budget = new PlanningBudget(0, 1_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var children = new ArrayList<GraphPlanningWork<String>>();
        long requested = kind == Kind.SMALLER ? 2 : 1;
        var owner = new CatalystPlanningWork<String>(CatalystPolicy.STOCK, budget, policy -> {
            boolean first = children.isEmpty();
            var graph = new GraphPlanningWork<>(compiler, "G", first ? requested : 1L,
                    !first && kind == Kind.STOCK ? Map.of("A", 1L) : Map.<String,Long>of(),
                    false, true, budget).catalysts(policy);
            children.add(graph);
            return graph;
        });
        String key = kind + " next=" + next + " cancelAtReplacement=" + inject;
        try {
            int n = 0;
            while (!owner.step()) {
                check(++n < 200_000, "no completion");
                if (children.size() == 1) continue;
                GraphPlan<String> exposed = null;
                try { exposed = owner.result(); }
                catch (IllegalStateException incomplete) { /* still in progress */ }
                if (inject) {
                    budget.cancel();
                    boolean cancelled = false;
                    GraphPlan<String> returned = null;
                    try { returned = owner.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT)); }
                    catch (CancellationException stop) { cancelled = true; }
                    System.out.println(key + " step=false earlyResult=" + (exposed != null) +
                            " latest=" + owner.latest().revision() + " threwCancel=" + cancelled +
                            " returned=" + (returned == null ? "-" : returned.result()));
                    check(cancelled && returned == null, "accepted a cancelled, visibly unfinished owner");
                    check(exposed == null, "result exposed before completion");
                    return;
                }
                check(exposed == null, "result exposed on a nonterminal replacement step");
            }
            check(children.size() == 2, "replacement was not considered");
            check(kind != Kind.SAME || !inject, "same-order control never yielded at replacement");
            var settled = owner.result();
            System.out.println(key + " completed at or after replacement, amount=" + settled.amount() +
                    " missing=" + settled.missing());
            check(settled.amount() == requested && settled.missing().equals(Map.of("A", requested)), "wrong original bill");
            check(owner.latest().plan() != null && PlanRetention.sameWitness(settled, owner.latest().plan()),
                    "snapshot disagrees with result");
            PlanVerifier.verifyRuntimeInventory(settled.fundedForVerification());
        } finally {
            owner.close();
            check(budget.reservedBytes() == 0, "residual " + budget.reservedBytes());
        }
    }
}
