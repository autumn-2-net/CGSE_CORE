// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletionException;

import static org.cgse.core.PlanningStatus.*;

/** Check terminal reasons against evidence visible before the order stops. */
public final class PlanningStatusTest {
    private static final GraphRecipe<String> MAKE = new GraphRecipe<>("make", "make",
            List.of(new GraphRecipe.Slot<>("raw", 2)), Map.of("book", 1L));

    public static void main(String[] args) {
        for (var stop : Stop.values()) {
            if (!stop.resourceLimit()) continue;
            retained(stop);
            verifyFailure(stop);
        }
        stoppedRequest();
        domain();
        closing();
    }

    private static GraphPlan<String> delivery(long count, boolean bill) {
        var plan = new GraphPlan<>("book", count, false, new PlanStep.Batch("make", count),
                Map.of("make", MAKE), Map.of("raw", count * 2), Map.of(),
                bill ? Map.of("raw", count * 2) : Map.of(), bill ? refill(true) : funded(), 0, 0);
        PlanVerifier.verify(bill ? plan.fundedForVerification() : plan);
        return plan;
    }

    private static void retained(Stop stop) {
        for (boolean bill : new boolean[]{false, true}) {
            var channel = new PlanChannel<String>(5);
            channel.input(Model.COMPLETE);
            channel.witness(delivery(bill ? 5 : 2, bill), true);
            var live = channel.latest();
            check(live.status().run() == Run.RUNNING && live.status().stop() == Stop.NONE &&
                    live.status().proof() == Proof.OPEN && live.status().plan() ==
                    (bill ? Plan.SEED_REFILL : Plan.PARTIAL), "premature conclusion");
            channel.proveOriginal();
            var terminal = channel.settle(live.plan(), stop, Model.COMPLETE);
            var last = channel.latest();
            check(last.plan() == terminal && terminal.steps() == live.plan().steps() &&
                    terminal.status().equals(new PlanningStatus(Run.FINISHED, stop,
                            live.status().plan(), Proof.INFEASIBLE, Model.COMPLETE)), "lost evidence or stop");
            check(live.status().proof() == Proof.OPEN && live.revision() < last.revision(), "mutated snapshot");
            channel.retire();
            check(last == channel.latest(), "close rewrote termination");
        }
    }

    private static void stoppedRequest() {
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        var work = new RequestPlanningWork<>(new GraphCompiler<>(List.of(MAKE)), "book", 5,
                Map.of("raw", 10L), Set.of(), null, false, false, "REPORT_MISSING_ITEMS",
                CatalystPolicy.MINIMAL, true, false, b, () -> false, ignored -> {});
        try {
            while (work.latest().plan() == null) check(!work.advance(null), "no progressive handoff");
            var before = work.latest();
            check(before.status().run() == Run.RUNNING && before.status().proof() == Proof.FEASIBLE,
                    "terminal state during execution");
            var paid = work.limited(new PlanningBudget.Exhausted(Stop.TIMEOUT));
            PlanVerifier.verify(paid);
            check(paid == work.result() && paid == work.latest().plan() &&
                    paid.status().equals(work.attempts().primary().status()) &&
                    paid.status().equals(new PlanningStatus(Run.FINISHED, Stop.TIMEOUT, Plan.FUNDED,
                            Proof.FEASIBLE, Model.COMPLETE)), "timeout hidden by paid work");
            check(work.limited(new PlanningBudget.Exhausted(Stop.MEMORY_LIMIT)) == paid, "late stop rewrote result");
        } finally {
            work.close();
        }
        check(b.reservedBytes() == 0, "request leaked");
    }

    private static void domain() {
        var root = new PlanChannel<String>(5);
        root.input(Model.INCOMPLETE);
        var local = new PlanChannel<String>(5);
        local.forward(root, PlanChannel.Scope.SUBSET);
        local.witness(delivery(5, true), true);
        local.proveOriginal();
        check(root.latest().status().conditionalPreview() && root.latest().status().model() == Model.INCOMPLETE,
                "restricted evidence escaped");
        check(!local.latest().status().in(Model.RESTRICTED).in(Model.COMPLETE).originalInfeasible(),
                "renaming a domain revived a discarded proof");
    }

    private static void closing() {
        var owner = new PlanChannel<String>(5);
        owner.retire();
        check(owner.latest().status().equals(stopped(Stop.CLOSED)), "unfinished close");
        owner = new PlanChannel<>(5);
        owner.witness(delivery(5, false), true);
        owner.abort(new CancellationException());
        check(owner.latest().status().stop() == Stop.CANCELLED &&
                owner.latest().status().proof() == Proof.FEASIBLE, "cancel lost historical evidence");
    }

    private static void verifyFailure(Stop stop) {
        var fault = new PlanningBudget.Exhausted(stop);
        check(PlanningFailure.status(new CompletionException(fault)).equals(stopped(stop)), "wrapped limit");
        var state = infeasible().withRun(stop);
        check(PlanningFailure.status(new CompletionException(new PlanningFailure(state, ""))).equals(state),
                "negative proof lost on failure");
    }

    private static void check(boolean yes, String description) {
        if (!yes) throw new AssertionError(description);
    }
}
