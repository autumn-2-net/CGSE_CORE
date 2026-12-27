// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Observe the actual portfolio using GraphPlanningWork.step only. Never drive the child. */
public final class SeedEventTest {
    enum At { TYPES, REPLACE, BILL, END }
    static void check(boolean b, String message) { if (!b) throw new AssertionError(message); }
    static Object field(Object obj, String name) throws ReflectiveOperationException {
        var f = obj.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(obj);
    }
    static GraphRecipe<String> make(String id, long held, String product) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("S", held),
                new GraphRecipe.Slot<>("R", 1)), Map.of("S", held, product, 1L));
    }
    static void replay(GraphPlan<String> p, boolean bill, long held) {
        check(p != null && p.target().equals("T") && p.amount() == 1 && p.preserveSeeds(), "wrong order");
        check(p.seeds().equals(Map.of("S", held)) && p.initial().equals(Map.of("S", held, "R", 1L)), "wrong loan");
        check(p.feasible() != bill && p.missing().equals(bill ? Map.of("R", 1L) : Map.of()), "wrong bill");
        PlanVerifier.verifyRuntimeInventory(p.feasible() ? p : p.fundedForVerification());
    }
    @SuppressWarnings("unchecked")
    private static void run(String[] args) throws Exception {
        var at = At.valueOf(args[0]);
        boolean direct = Boolean.parseBoolean(args[1]);
        boolean bill = at == At.BILL, change = at == At.REPLACE || at == At.END;
        var first = make("first", 8, "T");
        var finish = new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("M", 1)), Map.of("T", 1L));
        var rows = !change ? List.of(first) : direct ? List.of(first, make("smaller", 4, "T")) :
                List.of(first, make("smaller", 4, "M"), finish);
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var work = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 1,
                bill ? Map.of("S", 8L) : Map.of("S", 8L, "R", 1L), true, true, b).catalysts(CatalystPolicy.MINIMAL);
        String key = at + " direct=" + direct;
        try {
            for (int n = 0; n < 200_000; n++) {
                if (work.step()) {
                    check(at == At.END, "no requested boundary " + key + " " + work.result().result());
                    var answer = work.result();
                    replay(answer, false, 4);
                    check(work.latest().plan() == answer, "settled snapshot differs");
                    System.out.println(key + " completed " + answer.seeds() + " " + answer.seedOptimality());
                    return;
                }
                var search = (SeedPortfolio<String>) field(work, "seedOptimization");
                if (search == null || at == At.END) continue;
                var chosen = search.result();
                var proof = chosen.seedOptimality();
                if (change ? !chosen.seeds().equals(Map.of("S", 4L)) :
                        proof == null || !proof.cardinalityProven() || proof.quantitiesParetoProven()) continue;
                var entry = (GraphPlan<String>) field(work, "productionVerified");
                check(PlanRetention.sameWitness(entry, chosen) || search.productionVerifiedResult(chosen), "unverified incumbent");
                replay(chosen, bill, change ? 4 : 8);
                var view = work.latest();
                var live = view.plan();
                long cost = b.nodes();
                var terminal = work.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.SEARCH_LIMIT));
                check(b.nodes() == cost, "charged after cut");
                System.out.println(key + " verified=" + chosen.seeds() + "/" + proof + " visible=" +
                        (live == null ? "none" : live.seeds() + "/" + live.seedOptimality()) +
                        " limited=" + terminal.seeds() + "/" + terminal.seedOptimality() + " revision=" + view.revision());
                check(PlanRetention.sameWitness(chosen, terminal) && Objects.equals(proof, terminal.seedOptimality()),
                        "cut control lost physical or seed evidence");
                check(PlanRetention.sameWitness(live, chosen), "accepted seed word not visible");
                check(Objects.equals(proof, live.seedOptimality()), "accepted seed proof not visible");
                return;
            }
            throw new AssertionError("stalled");
        } finally {
            work.close();
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 0) { run(args); return; }
        for (var sample : List.of(
                "TYPES false",
                "TYPES true",
                "REPLACE false",
                "REPLACE true",
                "BILL false",
                "BILL true",
                "END false",
                "END true")) run(sample.split(" "));
    }
}
