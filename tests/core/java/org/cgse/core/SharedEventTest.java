// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** An ordinary DAG can replace an executable plan by a strictly cheaper executable plan. */
public final class SharedEventTest {
    enum At { ENTRY, ACCEPT, END }
    static void check(boolean b, String msg) { if (!b) throw new AssertionError(msg); }
    static GraphRecipe<String> make(String id, String... keys) {
        var output = new LinkedHashMap<String,Long>();
        for (String k : keys) output.put(k, 1L);
        return new GraphRecipe<>(id,id,List.of(new GraphRecipe.Slot<>("raw", 1)),output);
    }
    static long price(GraphPlan<String> p, boolean funded) {
        if (p == null) return -1;
        check(p.target().equals("T") && p.amount() == 1 && p.preserveSeeds() && p.seeds().isEmpty(), "bad contract");
        check(p.status().executable() == funded && p.initial().keySet().equals(Set.of("raw")), "wrong initial input");
        check(p.missing().equals(funded ? Map.of() : p.initial()), "wrong original-stock accounting");
        PlanVerifier.verifyRuntimeInventory(funded ? p : p.fundedForVerification());
        check(SequenceSummary.of(p.steps(), p.recipes()).delta("T").equals(BigInteger.ONE), "no manufacture");
        return p.initial().get("raw");
    }
    private static void run(String[] args) throws Exception {
        At at = At.valueOf(args[0]);
        var mode = GraphMode.valueOf(args[1]);
        boolean funded = Boolean.parseBoolean(args[2]);
        var inputs = List.of(new GraphRecipe.Slot<>("A", 1), new GraphRecipe.Slot<>("B", 1),
                new GraphRecipe.Slot<>("X", 2), new GraphRecipe.Slot<>("Y", 2));
        var rows = List.of(make("a","A","X","Y"), make("b","Y","X","B"),
                new GraphRecipe<>("finish","finish",inputs,Map.of("T",1L)));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20, () -> false, System::nanoTime);
        var w = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 1,
                funded ? Map.of("raw", 3L) : Map.of(), Set.of(), Map.of(), true, true, b, mode);
        String label = at + " " + mode + " funded=" + funded;
        try {
            GraphPlan<String> first = null;
            for (int i = 0; i < 200_000; i++) {
                boolean done = w.step();
                var snap = w.latest();
                if (mode == GraphMode.ACYCLIC) check(!snap.status().originalInfeasible() &&
                        (snap.plan() == null || snap.plan().seedOptimality() == null &&
                         (snap.plan().status().executable() || snap.plan().status().conditionalPreview())), "ACYCLIC scope");
                if (first == null && snap.plan() != null) first = snap.plan();
                long initial = price(first, funded), visible = price(snap.plan(), funded);
                if (!done && (at == At.END || first == null || at == At.ACCEPT && visible > 2)) continue;
                long before = b.nodes();
                var answer = done ? w.result() : w.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                long terminal = price(answer, funded);
                check(b.nodes() == before, "post-limit work");
                check(done == (at == At.END), "boundary not reached");
                if (done) check(terminal == 2, "wrong optimal raw amount");
                if (at == At.ACCEPT) {
                    check(terminal == 2 && initial >= terminal, "paid joint improvement discarded on cut");
                    check(price(first, funded) == initial, "mutated earlier snapshot");
                }
                check(terminal == visible, "snapshot lagged accepted joint amount " + label);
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
                "ENTRY FULL true",
                "ACCEPT FULL true",
                "ACCEPT ACYCLIC true",
                "ENTRY FULL false",
                "ACCEPT FULL false",
                "ACCEPT ACYCLIC false",
                "END FULL true")) run(sample.split(" "));
    }
}
