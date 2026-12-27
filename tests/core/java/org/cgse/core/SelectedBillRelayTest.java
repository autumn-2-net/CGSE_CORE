// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** A completed full-order comparison precedes any optional smaller-amount attempt. */
public final class SelectedBillRelayTest {
    enum Exit { STOP, COMPLETE, CANCEL }
    static void check(boolean b, String text) { if (!b) throw new AssertionError(text); }
    static Object read(Object object, String name) throws ReflectiveOperationException {
        var f = object.getClass().getDeclaredField(name);
        f.setAccessible(true); return f.get(object);
    }
    static GraphRecipe<String> recipe(String id, String key, long copies, String target, long out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, copies)), Map.of(target, out));
    }
    static long paid(GraphPlan<String> p) {
        check(p != null && !p.feasible() && p.amount() == 2 && p.target().equals("G"), "missing full-order bill");
        check(p.initialExact().equals(p.missingExact()) && p.missing().keySet().equals(Set.of("raw")), "wrong invoice");
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        check(SequenceSummary.of(p.steps(), p.recipes()).delta("G").compareTo(BigInteger.TWO) >= 0,
                "target stock substituted for manufacture");
        return p.missing().get("raw");
    }

    @SuppressWarnings("unchecked")
    static void run(boolean next, boolean reverse, long batch, boolean bounded, Exit exit) throws Exception {
        long x = reverse ? 1 : 100;
        var rows = List.of(recipe("useX", "X", 1, "A", 1), recipe("X", "raw", x, "X", 1),
                recipe("useY", "Y", 1, "A", 1), recipe("Y", "raw", 101 - x, "Y", 1),
                recipe("finish", "A", 1, "G", batch));
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var request = new RequestPlanningWork<>(new GraphCompiler<>(rows), "G", 2, Map.of(), Set.of(), null,
                false, true, "DEFAULT", CatalystPolicy.MINIMAL, false, bounded, b, () -> false,
                ignored -> { throw new AssertionError("unrequested fallback"); });
        String name = "next=" + next + " reverse=" + reverse + " batch=" + batch + " bounded=" + bounded + " " + exit;
        try {
            PlanningSnapshot<String> first = null;
            long firstCost = 0;
            for (int i = 0; i < 200_000; i++) {
                check(!request.advance(null), "no secondary probe " + name);
                var live = request.latest();
                if (live.plan() != null && first == null) {
                    first = live;
                    firstCost = paid(first.plan());
                }
                if (!Boolean.TRUE.equals(read(request, "partialSearch"))) continue;
                check(request.result() == null && request.reuseCandidate() == null, "premature completion");
                var selected = (GraphPlan<String>) read(request, "selected");
                long chosenCost = paid(selected), observed = paid(live.plan());
                if (bounded) check(!live.originalInfeasible() && live.plan().conditionalPreview(), "scope escape");
                check(live.requestedAmount() == 2 && paid(first.plan()) == firstCost, "mutated previous bill");
                System.out.println(name + " first=" + firstCost + " selected=" + chosenCost +
                        " exposed=" + observed + " revisions=" + first.revision() + "/" + live.revision());
                check(chosenCost == 2 / batch, "cheap route not selected in this control");
                GraphPlan<String> terminal;
                if (exit == Exit.COMPLETE) {
                    int remaining = 200_000;
                    while (!request.advance(null)) check(--remaining > 0, "probe stalled");
                    terminal = request.result();
                } else {
                    if (exit == Exit.CANCEL) b.cancel();
                    long work = b.nodes();
                    try {
                        terminal = request.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                        check(exit != Exit.CANCEL, "cancel was ignored");
                    } catch (java.util.concurrent.CancellationException cancellation) {
                        if (exit != Exit.CANCEL) throw cancellation;
                        System.out.println("CANCELLED " + name);
                        return;
                    }
                    check(b.nodes() == work, "charge after cut");
                }
                check(paid(terminal) == chosenCost && paid(request.latest().plan()) == chosenCost, "final invoice changed");
                check(paid(first.plan()) == firstCost, "mutated first receipt");
                check(observed == chosenCost, "larger paid invoice persisted into a new amount probe");
                if (firstCost > chosenCost) check(live.revision() > first.revision(), "missing upgrade event");
                return;
            }
            throw new AssertionError("did not enter craftLess");
        } finally {
            request.close();
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        for (String config : List.of(
                "false false 1 false STOP",
                "false false 2 false STOP",
                "false false 1 true COMPLETE",
                "false true 1 false STOP",
                "true false 1 false STOP")) {
            attempt(config.split(" "));
        }
    }

    private static void attempt(String[] args) throws Exception {
        run(Boolean.parseBoolean(args[0]), Boolean.parseBoolean(args[1]), Long.parseLong(args[2]),
                Boolean.parseBoolean(args[3]), Exit.valueOf(args[4]));
    }
}
