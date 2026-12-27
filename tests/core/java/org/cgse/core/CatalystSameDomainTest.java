// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Same immutable graph and inventory on both policy trials. Never create or set a proof flag. */
public final class CatalystSameDomainTest {
    private static Object read(Object owner, String field) throws ReflectiveOperationException {
        var member = owner.getClass().getDeclaredField(field);
        member.setAccessible(true);
        return member.get(owner);
    }

    private static GraphCompiler<String> recipes() {
        var s = new GraphRecipe<>("s", "s", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("g", 1L));
        var r = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("ore", 3)), Map.of("x", 1L));
        var a = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("alt", 17)), Map.of("g", 1L));
        return new GraphCompiler<>(List.of(s, r, a));
    }

    private static final Map<String,Long> STOCK = Map.of("ore", 1L);
    private static final PlanningBudget.Exhausted CUT = new PlanningBudget.Exhausted(PlanningBudget.Limit.MEMORY_LIMIT);
    private static void replay(GraphPlan<String> plan) {
        if (plan.feasible() || plan.amount() != 2 || !plan.target().equals("g") ||
                !plan.missing().equals(Map.of("ore", 5L)) || !plan.initial().equals(Map.of("ore", 6L)))
            throw new AssertionError("wrong invoice " + plan.result() + " " + plan.missing());
        PlanVerifier.verify(plan.fundedForVerification());
    }

    private static boolean cuttable(GraphPlanningWork<?> g) throws Exception {
        var paid = (GraphPlan<?>) read(g, "positiveRefillVerified");
        return paid != null && paid.conditionalPreview() && !g.originalProofComplete();
    }

    // The first child is permitted to close the stock question without displaying a bill.
    // The second computes a physically paid bill but has not yet closed that same stock question.
    private static void controlled(boolean next, boolean childCut) throws Exception {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 32L << 20, () -> false, System::nanoTime, next);
        var c = recipes();
        var children = new ArrayList<GraphPlanningWork<String>>();
        String label = "controlled next=" + next + " childCut=" + childCut;
        var trial = new CatalystPlanningWork<String>(CatalystPolicy.STOCK, b, policy -> {
            var gp = new GraphPlanningWork<>(c, "g", 2, STOCK, false, true, b)
                    .requestTrial(policy).missingPreview(!children.isEmpty());
            children.add(gp);
            return gp;
        });
        try {
            while (!trial.step()) {
                if (children.size() != 2 || !cuttable(children.get(1))) continue;
                var first = children.get(0).result();
                if (first.result() != GraphPlan.Result.INFEASIBLE || read(trial, "inventoryProof") == null)
                    throw new AssertionError("missing first proof " + first.result());
                if (childCut) {
                    replay(children.get(1).limited(CUT));
                    while (!trial.step()) { }
                } else trial.limited(CUT);
                if (!trial.originalProofComplete()) throw new AssertionError("lost original proof");
                replay(trial.result());
                if (!trial.result().conditionalPreview()) throw new AssertionError("unrelated proof applied to " + label);
                return;
            }
            throw new AssertionError("missing handoff " + label);
        } finally {
            trial.close();
            if (b.reservedBytes() != 0 || c.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("leaked policy state");
        }
    }

    // Real RequestPlanningWork. No factory substitution and no field writes.
    @SuppressWarnings("unchecked")
    private static void request(boolean next, boolean bounded, boolean childCut) throws Exception {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 32L << 20, () -> false, System::nanoTime, next);
        var c = recipes();
        String label = "request next=" + next + " bounded=" + bounded + " childCut=" + childCut;
        var rq = new RequestPlanningWork<>(c, "g", 2, STOCK, Set.of(), null, false, false, "DEFAULT",
                CatalystPolicy.STOCK, true, bounded, b, () -> false, ignored -> { throw new AssertionError("fallback"); });
        try {
            while (!rq.advance(null)) {
                var trial = (CatalystPlanningWork<String>) read(rq, "current");
                if (read(trial, "inventoryProof") == null) continue;
                var g = (GraphPlanningWork<String>) read(trial, "current");
                if (!cuttable(g)) continue;
                if (childCut) {
                    replay(g.limited(CUT));
                    while (!rq.advance(null)) { }
                } else rq.limited(CUT);
                var report = rq.attempts().primary();
                var p = rq.result();
                if (report.fullInfeasibilityProven() == bounded || report.refill() != p.result() ||
                        rq.attempts().fallback() != null || bounded && !p.conditionalPreview())
                    throw new AssertionError("wrong request scope " + rq.attempts());
                replay(p);
                if (!bounded && p.result() != GraphPlan.Result.MISSING_INPUT)
                    throw new AssertionError(label + " downgraded to " + p.result());
                return;
            }
            throw new AssertionError("missing handoff " + label);
        } finally {
            rq.close();
            if (b.reservedBytes() != 0 || c.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("leaked request state");
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean next : new boolean[]{false, true}) for (boolean child : new boolean[]{false, true}) {
            controlled(next, child);
            request(next, false, child);
            request(next, true, child);
        }
    }
}
