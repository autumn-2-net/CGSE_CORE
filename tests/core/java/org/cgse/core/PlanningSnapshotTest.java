// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

/** Evidence at the request boundary is immutable and scoped to the original quantity. */
public final class PlanningSnapshotTest {
    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }

    // Two registered routes have identical stoichiometry. No cycle, so
    // cardinality zero is a tight nonnegative lower bound on retained seeds.
    private static GraphPlan<String> make(String id, long n, boolean supplied) {
        var recipe = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("R", 1L)), Map.of("T", 1L));
        var plan = new GraphPlan<>("T", n, true, new PlanStep.Batch(id, n), Map.of(id, recipe),
                Map.of("R", n), Map.of(), supplied ? Map.of() : Map.of("R", n),
                supplied ? PlanningStatus.funded() : PlanningStatus.refill(false), 10, 20);
        PlanVerifier.verify(supplied ? plan : plan.fundedForVerification());
        return plan;
    }

    private static void labels() {
        var order = new PlanChannel<String>(3);
        order.select(make("make", 3, false));
        var first = order.latest();
        var before = first.plan().missingBoundary("R");
        var marked = first.plan().withMissingSources(GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE, Map.of());
        var next = first.plan().withMissingSourcesFrom(marked);
        check(before.equals(first.plan().missingBoundary("R")), "old labels changed");
        order.select(next);
        check(order.latest().revision() > first.revision() && next.missingBoundary("R").equals(marked.missingBoundary("R")),
                "unpublished labels");
    }

    private static void certificate() {
        var exact = new PlanChannel<String>(2);
        var plan = make("make", 2, true);
        var proof = new GraphPlan.SeedOptimality(0, 0, true, true, false);
        exact.select(plan.withSeedOptimality(proof));
        var other = new PlanChannel<String>(2);
        exact.forward(other, PlanChannel.Scope.SUBSET);
        check(other.latest().plan().seedOptimality() == null, "local proof promoted");
        var settled = exact.settle(plan.reported(PlanningStatus.funded(), 15, 27), PlanningStatus.Stop.COMPLETED, PlanningStatus.Model.COMPLETE);
        check(settled == exact.latest().plan() && proof.equals(settled.seedOptimality()), "lost optimality");
        check(other.latest().plan().seedOptimality() == null, "local proof escaped on final report");
    }

    private static void terminal() {
        var order = new PlanChannel<String>(3);
        var child = new PlanChannel<String>(3);
        child.forward(order, PlanChannel.Scope.EXACT);
        var accepted = make("make", 3, true);
        child.select(accepted);
        var finalPlan = order.settle(accepted, PlanningStatus.Stop.COMPLETED, PlanningStatus.Model.COMPLETE);
        check(PlanRetention.sameArchive(finalPlan, accepted) && finalPlan.status().equals(accepted.status()), "settlement");
        var end = order.latest();
        child.select(make("alternate", 3, true));
        check(order.latest() == end && end.plan() == finalPlan, "late worker changed final receipt");
    }

    private static void amount() {
        var order = new PlanChannel<String>(3);
        var small = new PlanChannel<String>(2);
        small.forward(order, PlanChannel.Scope.EXACT);
        small.select(make("make", 2, true));
        var partial = order.latest();
        check(partial.plan().amount() == 2 && !partial.status().originalInfeasible(), "partial word");
        order.proveOriginal(); // R x 2 cannot pay for three.
        var smaller = new PlanChannel<String>(1);
        smaller.forward(order, PlanChannel.Scope.EXACT);
        smaller.select(make("make", 1, true));
        var end = order.latest();
        check(end.status().originalInfeasible() && PlanRetention.sameArchive(end.plan(), partial.plan()) && end.status().plan() == PlanningStatus.Plan.PARTIAL && !partial.status().originalInfeasible(),
                "full proof and smaller delivery must coexist");

        var outer = new PlanChannel<String>(3);
        var rejected = new PlanChannel<String>(2);
        rejected.forward(outer, PlanChannel.Scope.EXACT);
        rejected.proveOriginal();
        rejected.select(make("make", 2, false));
        check(outer.latest().revision() == 0, "smaller bill or proof escaped");
    }

    public static void main(String[] args) {
        labels();
        certificate();
        terminal();
        amount();
    }
}
