// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Price and validate the same order at child completion, first publication, and owner interruption. */
public final class TerminalBillHandoffTest {
    private static final int LOTS = 20;

    static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
    }

    static PlanningBudget.Exhausted exhaust(PlanningBudget b, boolean memory) {
        try {
            if (memory) b.reserve(b.availableBytes() + 1);
            else {
                b.charge(b.remainingWork());
                b.charge(1);
            }
            throw new AssertionError("Expected an exhausted account");
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != (memory ? PlanningStatus.Stop.MEMORY_LIMIT : PlanningStatus.Stop.SEARCH_LIMIT))
                throw stop;
            return stop;
        }
    }

    static GraphPlan<String> cut(GraphPlanningWork<String> work, PlanningBudget b, boolean memory) {
        var stop = exhaust(b, memory);
        long paid = b.nodes(), visits = b.refillDiagnosticWork();
        var retained = work.limited(stop);
        if (paid != b.nodes() || visits != b.refillDiagnosticWork()) throw new AssertionError("Unpaid work at handoff");
        return retained;
    }

    private static GraphRecipe<String> rule(String id, String out, String in, long cost) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(in, cost)), Map.of(out, 1L));
    }

    private static List<GraphRecipe<String>> recipes(boolean series) {
        var rules = new ArrayList<GraphRecipe<String>>();
        if (series) {
            for (var side : List.of("A", "B")) {
                int price = side.equals("A") ? 2 : 3;
                for (int i = 0; i < 2; i++) {
                    String key = side + i;
                    rules.add(rule("mid" + key, key, "feed", price + i));
                    rules.add(rule("end" + key, side, key, 1));
                }
            }
        } else {
            rules.add(new GraphRecipe<>("both", "both", List.of(new GraphRecipe.Slot<>("feed", 5)),
                    Map.of("A", 1L, "B", 1L)));
        }
        rules.add(new GraphRecipe<>("finish", "finish", List.of(new GraphRecipe.Slot<>("A", 1),
                new GraphRecipe.Slot<>("B", 1)), Map.of("T", 1L)));
        return rules;
    }

    private static void verify(GraphPlan<String> p, boolean funded) {
        var bill = funded ? Map.of() : Map.of("feed", BigInteger.ONE);
        if (p == null || p.status().executable() != funded || p.amount() != LOTS || !p.target().equals("T") ||
                !p.missingExact().equals(bill) || !p.initialExact().equals(Map.of("feed", BigInteger.valueOf(5L * LOTS))))
            throw new AssertionError("Expected exactly five feed per item");
        PlanVerifier.verify(p.fundedForVerification());
        PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
    }

    private static void checkChild(boolean series, boolean funded) {
        var rules = recipes(series);
        var compiler = new GraphCompiler<>(rules);
        var stock = PlanningInventory.snapshot(Map.of("feed", 5L * LOTS - (funded ? 0 : 1)));
        var external = Set.<String>of();
        var b = budget();
        try (var batch = series ? new SeriesBatchAllocation<>(compiler, "T", LOTS, stock, Map.of(), external,
                     true, false, b, System.nanoTime()) : null;
             var balance = series ? null : new BalanceTrial<>(compiler, "T", LOTS, stock, external,
                     false, true, b, System.nanoTime())) {
            while (!(series ? batch.step() : balance.step())) {}
            var p = series ? batch.result() : balance.result();
            var receipt = series ? batch.assembly() : balance.assembly();
            verify(p, funded);
            exhaust(b, false);
            long before = b.nodes();
            if (receipt.checkedBill(p, compiler, stock, external) == funded ||
                    receipt.checkedBill(p, compiler, Map.of("feed", 5L * LOTS), external) ||
                    receipt.checkedBill(p, new GraphCompiler<>(rules), stock, external) ||
                    receipt.checkedBill(p, compiler, stock, Set.of("feed")))
                throw new AssertionError("Bill escaped its funding and binding scope");
            if (before != b.nodes()) throw new AssertionError("Checked bill required new work");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Child leaked");
    }

    private static void checkOwner(boolean series, boolean funded, boolean advance, boolean memory) {
        var b = budget();
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes(series)), "T", LOTS,
                Map.of("feed", 5L * LOTS - (funded ? 0 : 1)), false, true, b);
        try {
            while (work.latest().plan() == null) {
                if (work.step()) throw new AssertionError("No live receipt before completion");
            }
            var first = work.latest();
            verify(first.plan(), funded);
            if (first.status().originalInfeasible() == funded) throw new AssertionError("Wrong inventory proof");
            if (advance && work.step()) throw new AssertionError("Missing continuation after receipt");
            var plan = cut(work, b, memory);
            verify(plan, funded);
            if (!PlanRetention.sameWitness(first.plan(), plan) || work.originalProofComplete() == funded)
                throw new AssertionError("Lost first physical receipt or stock conclusion");
        } finally {
            work.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Owner leaked");
        }
    }

    public static void main(String[] args) {
        for (boolean series : List.of(false, true)) for (boolean funded : List.of(false, true)) {
            checkChild(series, funded);
            for (boolean advance : List.of(false, true)) for (boolean memory : List.of(false, true))
                checkOwner(series, funded, advance, memory);
        }
    }
}
