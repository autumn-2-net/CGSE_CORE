// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Same immutable graph and inventory on both policy trials. Never create or set a proof flag. */
public final class CatalystSameDomainTest {
    private static GraphCompiler<String> recipes() {
        var s = new GraphRecipe<>("s", "s", List.of(new GraphRecipe.Slot<>("x", 1)), Map.of("g", 1L));
        var r = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("ore", 3)), Map.of("x", 1L));
        var a = new GraphRecipe<>("a", "a", List.of(new GraphRecipe.Slot<>("alt", 17)), Map.of("g", 1L));
        return new GraphCompiler<>(List.of(s, r, a));
    }

    private static final Map<String,Long> STOCK = Map.of("ore", 1L);
    private static final PlanningBudget.Exhausted CUT = new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT);
    private static void replay(GraphPlan<String> plan) {
        if (plan.status().executable() || plan.amount() != 2 || !plan.target().equals("g") ||
                !plan.missing().equals(Map.of("ore", 5L)) || !plan.initial().equals(Map.of("ore", 6L)))
            throw new AssertionError("wrong invoice " + plan.status() + " " + plan.missing());
        PlanVerifier.verify(plan.fundedForVerification());
    }

    private static boolean cuttable(GraphPlanningWork<?> g) {
        var paid = g.latest().plan();
        return paid != null && paid.status().conditionalPreview() && !g.originalProofComplete();
    }

    // The first child is permitted to close the stock question without displaying a bill.
    // The second computes a physically paid bill but has not yet closed that same stock question.
    private static void controlled(boolean childCut) {
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 32L << 20, () -> false, System::nanoTime);
        var c = recipes();
        var children = new ArrayList<GraphPlanningWork<String>>();
        String label = "controlled childCut=" + childCut;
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
                if (first.status().proof() != PlanningStatus.Proof.INFEASIBLE || !children.get(0).originalProofComplete())
                    throw new AssertionError("missing first proof " + first.status());
                if (childCut) {
                    replay(children.get(1).limited(CUT));
                    while (!trial.step()) { }
                } else trial.limited(CUT);
                if (!trial.originalProofComplete()) throw new AssertionError("lost original proof");
                replay(trial.result());
                if (!trial.result().status().originalInfeasible() || !trial.result().status().preview()
                        || trial.result().refillOptimality() != null || trial.result().status().stop() != CUT.limit())
                    throw new AssertionError("wrong order or bill scope " + label);
                return;
            }
            throw new AssertionError("missing handoff " + label);
        } finally {
            trial.close();
            if (b.reservedBytes() != 0 || c.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("leaked policy state");
        }
    }

    // Locate the receipt and original-stock proof independently. Replay
    // at each observed work boundary with a new compiler and a real cap.
    private static long request(boolean bounded, boolean waitForProof, long cap) {
        var b = new PlanningBudget(0, cap == 0 ? 2_000_000 : cap, 2_000_000, 0, 32L << 20,
                () -> false, System::nanoTime);
        var c = recipes();
        var rq = new RequestPlanningWork<>(c, "g", 2, STOCK, Set.of(), null, false, false, "DEFAULT",
                CatalystPolicy.STOCK, true, bounded, b, () -> false, ignored -> { throw new AssertionError("fallback"); });
        try {
            boolean interrupted = false;
            while (!rq.advance(null)) {
                if (cap > 0) continue;
                var offer = rq.latest().plan();
                if (offer == null || !offer.status().preview() ||
                        waitForProof != rq.latest().status().originalInfeasible()) continue;
                replay(offer);
                rq.limited(CUT);
                interrupted = true;
                break;
            }
            if (cap == 0 && !interrupted) throw new AssertionError("No pending receipt");
            var report = rq.attempts().primary();
            var plan = rq.result();
            if (report.status().originalInfeasible() != waitForProof || report.status().plan() != plan.status().plan() ||
                    rq.attempts().fallback() != null ||
                    report.status().stop() != (cap == 0 ? PlanningStatus.Stop.MEMORY_LIMIT : PlanningStatus.Stop.SEARCH_LIMIT) ||
                    cap > 0 && b.remainingWork() != 0)
                throw new AssertionError("Wrong request scope " + rq.attempts());
            replay(plan);
            if (waitForProof ? plan.status().plan() != PlanningStatus.Plan.REFILL : !plan.status().conditionalPreview())
                throw new AssertionError("Wrong bill scope " + plan.status());
            return b.searchWork();
        } finally {
            rq.close();
            if (b.reservedBytes() != 0 || c.cacheMetrics().activeSearches() != 0)
                throw new AssertionError("Leaked request state");
        }
    }

    public static void main(String[] args) {
        controlled(false);
        controlled(true);
        for (boolean proof : List.of(false, true)) {
            long cut = request(false, proof, 0);
            request(false, proof, cut);
            request(true, false, cut);
        }
        request(true, false, 0);
    }
}
