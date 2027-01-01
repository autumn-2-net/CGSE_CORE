// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** A receipt belongs to the current inventory and execution order. */
public final class SeedProductionReceiptTest {
    private static GraphRecipe<String> rule(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().sorted(Map.Entry.comparingByKey())
                .map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }

    private enum Order { ZERO_NET, STALE, INHERITED, SMALLER, SERIAL }

    private static void reuse(Order order, GraphCompiler<String> compiler, GraphPlan<String> original,
                              Map<String, Long> stock) {
        var b = new PlanningBudget(0, 2_000_000, () -> false);
        var work = new GraphPlanningWork<>(compiler, "T", 1, stock, true, true, b).reuseCandidate(original);
        try {
            while (!work.step()) {
                var plan = work.latest().plan();
                if (plan != null && plan.status().executable() && order != Order.INHERITED)
                    throw new AssertionError("stale plan published during verification");
            }
            var plan = work.result();
            if (plan.status().executable() != (order == Order.INHERITED))
                throw new AssertionError(order + " " + plan.status());
            switch (order) {
                case ZERO_NET -> {
                    if (!plan.missingExact().isEmpty()) throw new AssertionError("no positive production");
                }
                case STALE -> {
                    if (!plan.missing().equals(Map.of("R", 1L)))
                        throw new AssertionError("stale bill " + plan.missing());
                    PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
                }
                case INHERITED -> {
                    if (!plan.initial().equals(stock)) throw new AssertionError("wrong paid word");
                    PlanVerifier.verifyRuntimeInventory(plan);
                }
                default -> throw new AssertionError(order);
            }
        } finally {
            work.close();
            if (b.reservedBytes() != 0) throw new AssertionError("reuse storage");
        }
    }

    private static int check(Order order, int stop) {
        boolean zero = order == Order.ZERO_NET;
        boolean replay = order == Order.SERIAL;
        boolean child = order == Order.SMALLER;
        var first = zero ? rule("first", Map.of("T", 1L), Map.of("T", 1L)) :
                replay ? rule("first", Map.of("S", 1L, "R", 1L), Map.of("M", 1L)) :
                rule("first", Map.of("S", 8L, "R", 1L), Map.of("T", 1L, "S", 8L));
        var second = replay ? rule("second", Map.of("M", 1L), Map.of("S", 1L, "T", 1L)) :
                rule("second", Map.of("S", 4L, "R", 1L), Map.of("S", 4L, "T", 1L));
        var compiler = new GraphCompiler<>(child || replay ? List.of(first, second) : List.of(first));
        var stock = zero ? Map.of("T", 2L) : order == Order.STALE ? Map.of("S", 8L) : replay ?
                Map.of("S", 1L, "R", 2L) : Map.of("S", 8L, "R", 1L);
        Map<String, Long> mandatory = replay ? Map.of("S", 1L) : Map.of();
        var n = replay ? 2 : 1;
        var firstPlan = new GraphPlan<>("T", n, true,
                replay ? new PlanStep.Sequence(List.of(new PlanStep.Batch("first", 2), new PlanStep.Batch("second", 2))) :
                        new PlanStep.Batch("first", 1),
                replay ? Map.of("first", first, "second", second) : Map.of("first", first),
                zero ? Map.of("T", 2L) : replay ? Map.of("R", 2L, "S", 2L) : first.inputs(),
                zero ? Map.of("T", 1L) : Map.of("S", replay ? 2L : 8L),
                replay ? Map.of("S", 1L) : Map.of(),
                replay ? PlanningStatus.refill(true) : PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(firstPlan.fundedForVerification());
        if (!zero) firstPlan.markNetProductionVerified();

        // Observe every external cancellation point up to the first
        // physically checked replacement. An inherited word is not a receipt.
        var checks = new AtomicInteger();
        var b = new PlanningBudget(0, 2_000_000, () -> checks.incrementAndGet() >= stop && stop > 0);
        try (var search = new SeedPortfolio<>(compiler, firstPlan, stock, mandatory, Set.of(), Set.of(), true, b)) {
            if (search.productionVerifiedResult(firstPlan)) throw new AssertionError("unchecked receipt");
            if (!child && !replay) {
                reuse(order, compiler, firstPlan, stock);
                return 0;
            }
            var wanted = Map.of("S", replay ? 1L : 4L);
            try {
                while (!search.step() && !search.result().seeds().equals(wanted)) {}
            } catch (CancellationException cancelled) {
                if (stop == 0) throw cancelled;
                if (!PlanRetention.sameWitness(search.result(), firstPlan) ||
                        !search.result().missing().equals(firstPlan.missing()) ||
                        search.productionVerifiedResult(search.result()))
                    throw new AssertionError("unverified replacement escaped at " + stop);
                return 0;
            }
            var plan = search.result();
            if (stop != 0 || !plan.status().executable() || !plan.seeds().equals(wanted) ||
                    !search.productionVerifiedResult(plan) || search.productionVerifiedResult(firstPlan) ||
                    !plan.initial().equals(Map.of("R", (long) n, "S", wanted.get("S"))))
                throw new AssertionError("wrong checked replacement " + order + " " + plan.seeds());
            PlanVerifier.verifyRuntimeInventory(plan);
            return checks.get();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("seed storage");
        }
    }

    public static void main(String[] args) {
        for (var order : Order.values()) {
            int checks = check(order, 0);
            for (int i = 1; i <= checks; i++) check(order, i);
            System.out.println(order + " cancellation points=" + checks);
        }
    }
}
