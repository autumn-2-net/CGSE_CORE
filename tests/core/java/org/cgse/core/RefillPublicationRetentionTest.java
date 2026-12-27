// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.atomic.AtomicLong;

/** Crossing a budget edge after a fully rechecked funded option cannot restore an older bill. */
public final class RefillPublicationRetentionTest {
    private static GraphRecipe<String> recipe(String key) {
        return new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, 1)), Map.of("T", 1L));
    }

    private static GraphPlan<String> plan(GraphRecipe<String> r, boolean missing) {
        var quantity = Map.of(r.id(), 1L);
        return new GraphPlan<>("T", 1, false, new PlanStep.Batch(r.id(), 1), Map.of(r.id(), r),
                quantity, Map.of(), missing ? quantity : Map.of(), missing ? GraphPlan.Result.MISSING_INPUT
                : GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL, 0, 0);
    }

    private static RefillWitnessCheck<String> checker(GraphCompiler<String> compiler, PlanningBudget budget) {
        return new RefillWitnessCheck<>(compiler, Map.of("X", 1L), Set.of(), Map.of(), Set.of(), true, budget);
    }

    private static void run(String mode) {
        var first = recipe("Y");
        var last = recipe("X");
        var compiler = new GraphCompiler<>(List.of(first, last));
        var old = plan(first, true);
        var funded = plan(last, false);
        PlanVerifier.verify(old.fundedForVerification());
        PlanVerifier.verify(funded);
        var sample = new PlanningBudget(0, 100000, () -> false);
        var proof = checker(compiler, sample);
        int steps = 1;
        while (!proof.step(funded)) steps++;
        if (!proof.accepted()) throw new AssertionError("valid funded control");
        proof.reset();
        long at = sample.nodes();
        if (sample.reservedBytes() != 0) throw new AssertionError("sample memory");
        var now = new AtomicLong();
        long work = switch (mode) {
            case "exact" -> at;
            case "partial" -> at - 1;
            default -> 100000;
        };
        var budget = new PlanningBudget(1, work, 1L << 20, () -> false, now::get);
        var proposal = mode.equals("foreign") ? plan(recipe("X"), false) : funded;
        try (var publication = new RefillPublication<>(old, proposal, budget).recheck(checker(compiler, budget))) {
            int n = 0;
            try {
                while (!publication.step()) {
                    if (++n == steps && mode.equals("timeout")) now.set(1_000_000);
                    if (mode.equals("yield") && n == steps) break;
                    if (n > 1000) throw new AssertionError("no progress");
                }
            } catch (PlanningBudget.Exhausted limit) {
                if (mode.equals("timeout") ? limit.limit() != PlanningBudget.Limit.TIMEOUT
                        : limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw limit;
            }
            var actual = publication.result();
            boolean valid = !mode.equals("partial") && !mode.equals("foreign");
            System.out.println(mode + " verifiedAt=" + at + " work=" + budget.nodes() +
                    " turns=" + n + " observed=" + actual.result());
            if (actual.feasible() != valid || valid && actual.steps() != funded.steps())
                throw new AssertionError("funded handoff: " + mode + " " + actual.missingExact());
            if (valid) PlanVerifier.verify(actual);
            else if (actual.steps() != old.steps()) throw new AssertionError("lost old witness");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("leaked replay at " + mode);
    }

    public static void main(String[] args) {
        for (var mode : args.length == 0 ? new String[]{"control", "partial", "foreign", "yield", "exact", "timeout"} : args)
            run(mode);
    }
}
