// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** Real paid bill, followed by a strictly cheaper paid bill for exactly the same goal. */
public final class ExpansionEventTest {
    enum At { CHILD, CHOICE, END }
    static void check(boolean ok, String text) { if (!ok) throw new AssertionError(text); }
    static GraphRecipe<String> row(String name, String input, long count, String output) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(input, count)), Map.of(output, 1L));
    }
    static long price(GraphPlan<String> p, int extras) {
        if (p == null) return -1;
        check(p.target().equals("G") && p.amount() == 1 && !p.status().executable() && p.seeds().isEmpty(), "wrong order");
        check(p.missingExact().equals(p.initialExact()) && !p.missing().containsKey("G"), "wrong ledger");
        check(p.missing().size() == 1 + extras && p.missing().containsKey("raw"), "wrong material");
        for (int i = 0; i < extras; i++) check(p.missing().get("side" + i) == i + 7L, "changed side input");
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
        check(SequenceSummary.of(p.steps(), p.recipes()).delta("G").equals(BigInteger.ONE), "not manufactured");
        return p.missing().get("raw");
    }
    static void scope(GraphMode mode, PlanningSnapshot<String> s) {
        if (mode != GraphMode.ACYCLIC) return;
        check(!s.status().originalInfeasible(), "ACYCLIC proof escape");
        var p = s.plan();
        if (p == null) return;
        check(p.status().conditionalPreview() && p.seedOptimality() == null, "ACYCLIC claim");
        for (var alt : p.alternatives()) check(alt.status().conditionalPreview() && alt.seedOptimality() == null, "ACYCLIC option claim");
    }
    private static void run(String[] args) throws Exception {
        At at = At.valueOf(args[0]);
        var mode = GraphMode.valueOf(args[1]);
        int extras = Integer.parseInt(args[2]);
        boolean stock = Boolean.parseBoolean(args[3]);
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.add(new GraphRecipe.Slot<>("A", 1));
        for (int i = 0; i < extras; i++) inputs.add(new GraphRecipe.Slot<>("side" + i, i + 7));
        var rows = List.of(row("useX", "X", 1, "A"), row("X", "raw", 100, "X"),
                row("useY", "Y", 1, "A"), row("Y", "raw", 1, "Y"),
                new GraphRecipe<>("finish", "finish", inputs, Map.of("G", 1L)));
        // The unrestricted search can now go straight to the cheap bill.
        // Obtain a real, independently checked first bill on the expensive
        // route, but never transfer its local negative result.
        var a = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var branch = new GraphPlanningWork<>(new GraphCompiler<>(List.of(rows.get(0), rows.get(1), rows.get(4))),
                "G", 1, stock ? Map.of("G", 1L) : Map.of(), Set.of(), Map.of(), false, true, a, mode);
        var owner = new PlanChannel<String>(1);
        try {
            while (!branch.step()) {}
            owner.witness(branch.result(), false);
        } finally { branch.close(); }
        var original = owner.latest();
        check(price(original.plan(), extras) == 100 && !original.status().originalInfeasible(), "initial branch");
        check(a.reservedBytes() == 0, "branch retained memory");
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var w = new GraphPlanningWork<>(new GraphCompiler<>(rows), "G", 1,
                stock ? Map.of("G", 1L) : Map.of(), Set.of(), Map.of(), false, true, b, mode)
                .catalysts(CatalystPolicy.MINIMAL);
        String label = at + " " + mode + " extras=" + extras + " stock=" + stock;
        try {
            boolean first = true;
            for (int i = 0; i < 300_000; i++) {
                boolean done = w.step();
                var s = w.latest();
                scope(mode, s);
                if (done) {
                    check(at == At.END, "missing pre-terminal handoff " + label);
                    check(price(w.result(), extras) == 1 && w.result() == s.plan(), "missing final low bill");
                    return;
                }
                if (at == At.END || s.plan() == null || price(s.plan(), extras) > 1) continue;
                if (first && at == At.CHOICE) { first = false; continue; }
                var seen = price(s.plan(), extras);
                owner.improve(s.plan(), mode == GraphMode.FULL);
                check(price(owner.latest().plan(), extras) == 1 && !owner.latest().status().originalInfeasible(), label);
                long work = b.nodes();
                var answer = w.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                check(b.nodes() == work, "late work");
                long finalCost = price(answer, extras);
                scope(mode, w.latest());
                check(finalCost == 1, "cut did not select cheaper approved word");
                check(seen == finalCost, "strictly better paid bill missing from live snapshot");
                check(price(original.plan(), extras) == 100 && original.revision() < owner.latest().revision(),
                        "history changed");
                return;
            }
            throw new AssertionError("stalled");
        } finally {
            w.close();
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) { run(args); return; }
        for (var sample : List.of(
                "CHILD FULL 0 false",
                "CHOICE FULL 0 false",
                "CHILD FULL 2 false",
                "CHILD FULL 0 true",
                "CHILD ACYCLIC 0 false",
                "CHOICE ACYCLIC 0 false",
                "END ACYCLIC 0 false",
                "END FULL 0 false")) run(sample.split(" "));
    }
}
