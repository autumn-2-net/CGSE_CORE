// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** A completed full-order comparison precedes any optional smaller-amount attempt. */
public final class SelectedBillRelayTest {
    enum Exit { STOP, COMPLETE, CANCEL }
    static void check(boolean b, String text) { if (!b) throw new AssertionError(text); }
    static GraphRecipe<String> recipe(String id, String key, long copies, String target, long out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, copies)), Map.of(target, out));
    }
    static long paid(GraphPlan<String> p) {
        check(p != null && !p.status().executable() && p.amount() == 2 && p.target().equals("G"), "missing full-order bill");
        check(p.initialExact().equals(p.missingExact()) && p.missing().keySet().equals(Set.of("raw")), "wrong invoice");
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        check(SequenceSummary.of(p.steps(), p.recipes()).delta("G").compareTo(BigInteger.TWO) >= 0,
                "target stock substituted for manufacture");
        return p.missing().get("raw");
    }

    static void run(boolean reverse, long batch, boolean bounded, Exit exit) throws Exception {
        long x = reverse ? 1 : 100;
        var rows = List.of(recipe("useX", "X", 1, "A", 1), recipe("X", "raw", x, "X", 1),
                recipe("useY", "Y", 1, "A", 1), recipe("Y", "raw", 101 - x, "Y", 1),
                recipe("finish", "A", 1, "G", batch));
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var request = new RequestPlanningWork<>(new GraphCompiler<>(rows), "G", 2, Map.of(), Set.of(), null,
                false, true, "DEFAULT", CatalystPolicy.MINIMAL, false, bounded, b, () -> false,
                ignored -> { throw new AssertionError("unrequested fallback"); });
        String name = "reverse=" + reverse + " batch=" + batch + " bounded=" + bounded + " " + exit;
        try {
            PlanningSnapshot<String> first = null;
            long firstCost = 0, best = Long.MAX_VALUE;
            while (true) {
                boolean done = request.advance(null);
                var live = request.latest();
                if (live.plan() != null && first == null) {
                    first = live;
                    firstCost = paid(first.plan());
                }
                check(live.plan() != null || first == null, "lost verified invoice");
                if (live.plan() == null) { check(!done, "no invoice"); continue; }
                long observed = paid(live.plan()), chosenCost = 2 / batch;
                // Every path ends in one of these two exact costs or a mix.
                check(chosenCost <= observed && observed <= best, "worse invoice " + observed + " after " + best);
                best = observed;
                if (observed != chosenCost) { check(!done, "lost cheaper producer " + name); continue; }
                if (bounded) check(!live.status().originalInfeasible() && live.plan().status().conditionalPreview(), "scope escape");
                check(live.requestedAmount() == 2 && paid(first.plan()) == firstCost, "mutated previous bill");
                GraphPlan<String> terminal;
                if (exit == Exit.COMPLETE) {
                    while (!done) {
                        done = request.advance(null);
                        check(paid(request.latest().plan()) == chosenCost, "lost live improvement");
                    }
                    terminal = request.result();
                } else {
                    check(!done && request.result() == null && request.reuseCandidate() == null,
                            "no interruptible publication");
                    if (exit == Exit.CANCEL) b.cancel();
                    long work = b.nodes();
                    try {
                        terminal = request.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                        check(exit != Exit.CANCEL, "cancel was ignored");
                    } catch (java.util.concurrent.CancellationException cancellation) {
                        if (exit != Exit.CANCEL) throw cancellation;
                        return;
                    }
                    check(b.nodes() == work, "charge after cut");
                }
                check(paid(terminal) == chosenCost && paid(request.latest().plan()) == chosenCost, "final invoice changed");
                check(paid(first.plan()) == firstCost, "mutated first receipt");
                if (firstCost > chosenCost) check(live.revision() > first.revision(), "missing upgrade event");
                return;
            }
        } finally {
            request.close();
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean reverse : List.of(false, true))
            for (long batch : List.of(1L, 2L))
                for (boolean bounded : List.of(false, true))
                    for (var exit : Exit.values()) run(reverse, batch, bounded, exit);
    }
}
