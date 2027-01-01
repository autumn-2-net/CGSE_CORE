// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CountProof.Verdict.VERIFIED;

/** Exercise the public captured-order boundary, including coexisting debt and proof. */
public final class CapturedServiceIsolationTest {
    private static final long MEMORY = 32L << 20, REPLAY = 2_000_000;
    private static final Set<String> OPTIONAL = Set.of("capture.terminal", "capture.exchange", "capture.demand",
            "capture.counts", "capture.balance", "capture.forward", "capture.support", "capture.provisional_price",
            "capture.stock_frontier", "capture.startup_probe", "capture.recovery");

    private static Input<Integer> slot(int... keys) {
        var choices = new ArrayList<Candidate<Integer>>();
        for (int key : keys) choices.add(new Candidate<>(new Amount<>(key, 1), null, false));
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    @SafeVarargs
    private static CapturedCatalog.Entry<Integer> make(String id, int output, Input<Integer>... inputs) {
        return new CapturedCatalog.Entry<>(id, id,
                new CapturedRecipe<>(List.of(inputs), List.of(new Amount<>(output, 1)), true, false));
    }

    private static void verify(List<CapturedCatalog.Entry<Integer>> rules, Map<Integer, Long> stock,
                               boolean payable, Set<String> disabled, long limit) {
        var budget = new PlanningBudget(0, limit, limit, 8192, MEMORY, () -> false, System::nanoTime)
                .disableAlgorithms(disabled);
        budget.enableAlgorithmMetrics();
        var work = new CapturedCatalog<>(rules).begin(0, 2, stock, false, true, budget);
        var anchor = work.proofTarget(REPLAY, MEMORY);
        try { PlanRetention.solve(work, budget); }
        catch (PlanningBudget.Exhausted limitHit) {
            if (limitHit.limit() == null || limit >= 500_000) throw limitHit;
        }
        var event = work.latest();
        var metrics = budget.algorithmMetrics();
        if (!Collections.disjoint(metrics.algorithms().keySet(), disabled))
            throw new AssertionError("Disabled algorithm booked " + disabled + " " + metrics.algorithms().keySet());
        if (budget.reservedBytes() != 0 || PlanningBudget.units(budget.admittedTicks(false)) > limit ||
                PlanningBudget.units(budget.admittedTicks(true)) > limit)
            throw new AssertionError("Unbalanced attempt " + disabled + " " + limit + " bytes=" + budget.reservedBytes() +
                    " search=" + budget.searchWork() + " compile=" + budget.compilationWork());
        var plan = event.plan();
        if (payable && event.status().originalInfeasible() || plan != null && plan.status().executable() && !payable)
            throw new AssertionError("Invalid stock conclusion " + disabled);
        if (limit >= 500_000 && disabled.isEmpty() &&
                (plan == null || !PlanRetention.usable(plan) || plan.status().executable() != payable))
            throw new AssertionError("No verified baseline answer " + budget.diagnostics());
        if (plan == null || !PlanRetention.usable(plan)) {
            if (!event.status().originalInfeasible()) return;
        } else {
            PlanVerifier.verify(plan.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(plan.fundedForVerification());
        }
        var receipt = plan != null && PlanRetention.usable(plan) ? event.receipt() : event.originalReceipt();
        if (receipt == null) throw new AssertionError("Missing receipt " + disabled + " " + limit + " " + event);
        var proof = receipt.certificate(REPLAY, MEMORY);
        var replay = CapturedProof.verifyAgainst(proof, anchor, REPLAY, MEMORY);
        if (!replay.anchored() || replay.evidence() != VERIFIED ||
                plan != null && PlanRetention.usable(plan) && (plan.status().executable() ? replay.execution() : replay.conditional()) != VERIFIED)
            throw new AssertionError("Unverified result " + disabled + " " + replay);
    }

    public static void main(String[] args) {
        // Inputs 1 and 2 are interchangeable. A and B can run once
        // each, or A twice with two units of 3. If only one raw item
        // is present, no choice of slots can pay for two products.
        var a = make("A", 0, slot(1, 2), slot(3));
        var b = make("B", 0, slot(2, 1), slot(4));
        var terminal = List.of(a);
        var split = List.of(a, b);
        for (var rules : List.of(terminal, split, List.of(b, a))) {
            for (boolean payable : List.of(true, false)) {
                var stock = Map.of(1, 1L, 2, payable ? 1L : 0L, 3, rules.size() == 1 ? 2L : 1L, 4, 1L);
                for (var disabled : List.of(Set.<String>of(), OPTIONAL)) verify(rules, stock, payable, disabled, 500_000);
                for (String id : OPTIONAL) verify(rules, stock, payable, Set.of(id), 500_000);
                for (long work : new long[] {64, 256, 1_024, 4_096})
                    verify(rules, stock, payable, Set.of("capture.support", "capture.forward"), work);
            }
        }
    }
}
