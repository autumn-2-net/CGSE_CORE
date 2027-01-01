// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Stop at each new loan or proof visible to the owner of a real order. */
public final class SeedEventTest {
    private enum Order { ORIGINAL, DIRECT, INDIRECT, BILL }

    private static void check(boolean b, String message) { if (!b) throw new AssertionError(message); }

    private static GraphRecipe<String> make(String id, long held, String product) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("S", held),
                new GraphRecipe.Slot<>("R", 1)), Map.of("S", held, product, 1L));
    }

    private static void replay(GraphPlan<String> p, boolean bill, long held) {
        check(p != null && p.target().equals("T") && p.amount() == 1 && p.preserveSeeds(), "wrong order");
        check(p.seeds().equals(Map.of("S", held)) && p.initial().equals(Map.of("S", held, "R", 1L)), "wrong loan");
        check(p.status().executable() != bill && p.missing().equals(bill ? Map.of("R", 1L) : Map.of()), "wrong bill");
        PlanVerifier.verifyRuntimeInventory(p.status().executable() ? p : p.fundedForVerification());
    }

    private static void verify(Order order, GraphPlan<String> plan) {
        long held = plan.seeds().getOrDefault("S", 0L);
        boolean reduced = order == Order.DIRECT || order == Order.INDIRECT;
        check(held == 8 || reduced && held == 4, "no such loan");
        replay(plan, order == Order.BILL, held);
        for (var option : plan.alternatives())
            PlanVerifier.verifyRuntimeInventory(option.fundedForVerification());
        var proof = plan.seedOptimality();
        check(proof == null || proof.types() == 1 && proof.lowerTypeBound() <= 1 &&
                (!proof.quantitiesParetoProven() || held == (reduced ? 4 : 8)), "wrong minimum");
    }

    private static List<GraphPlan<String>> run(Order order, boolean force, GraphPlan<String> stop,
                                                PlanningStatus.Stop reason) {
        var first = make("first", 8, "T");
        var rows = switch (order) {
            case DIRECT -> List.of(first, make("smaller", 4, "T"));
            case INDIRECT -> List.of(first, make("smaller", 4, "M"), new GraphRecipe<>("finish", "finish",
                    List.of(new GraphRecipe.Slot<>("M", 1)), Map.of("T", 1L)));
            default -> List.of(first);
        };
        var stock = order == Order.BILL ? Map.of("S", 8L) : Map.of("S", 8L, "R", 1L);
        var b = new PlanningBudget(0, 2_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
        var changes = new ArrayList<GraphPlan<String>>();
        var work = new GraphPlanningWork<>(new GraphCompiler<>(rows), "T", 1, stock, true, force, b)
                .catalysts(CatalystPolicy.MINIMAL);
        try {
            long last = -1;
            while (!work.step()) {
                var view = work.latest();
                if (last == view.revision()) continue;
                check(last < view.revision(), "snapshot revision reversed");
                last = view.revision();
                var plan = view.plan();
                if (plan == null) continue;
                verify(order, plan);
                if (changes.stream().noneMatch(previous -> same(previous, plan))) changes.add(plan);
                if (stop != null && same(stop, plan)) {
                    long before = b.searchWork();
                    var retained = work.limited(new PlanningBudget.Exhausted(reason));
                    verify(order, retained);
                    check(PlanRetention.sameWitness(retained, plan) && same(retained, plan), "limit lost an accepted word or its proof");
                    check(work.step() && work.result() == retained && b.searchWork() == before,
                            "late search or replay after stop");
                    return changes;
                }
            }
            check(stop == null, "published improvement not reproducible");
            var answer = work.result();
            verify(order, answer);
            long expected = order == Order.DIRECT || order == Order.INDIRECT ? 4L : 8L;
            check(answer.seeds().equals(Map.of("S", expected)), "smaller loan not retained");
            check(work.latest().plan() == answer && work.step(), "settled snapshot differs");
            System.out.println(order + " force=" + force + " events=" + changes.size() + " work=" + b.searchWork());
            return changes;
        } finally {
            work.close();
            check(b.reservedBytes() == 0, "residual " + b.reservedBytes());
        }
    }

    private static boolean same(GraphPlan<String> left, GraphPlan<String> right) {
        return left.seeds().equals(right.seeds()) && Objects.equals(left.seedOptimality(), right.seedOptimality());
    }

    public static void main(String[] args) {
        for (var order : Order.values()) for (boolean force : List.of(false, true)) {
            var changes = run(order, force, null, null);
            check(!changes.isEmpty(), "no verified prefix for " + order);
            for (var event : changes) {
                run(order, force, event, PlanningStatus.Stop.SEARCH_LIMIT);
                run(order, force, event, PlanningStatus.Stop.MEMORY_LIMIT);
            }
        }
    }
}
