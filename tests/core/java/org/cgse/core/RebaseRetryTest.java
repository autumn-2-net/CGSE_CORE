// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A transient shared-memory refusal must never advance an uncommitted ledger entry. */
public final class RebaseRetryTest {
    private static GraphPlan<String> make(String key) {
        var recipe = new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, 1L)), Map.of("T", 1L));
        var p = new GraphPlan<>("T", 1, false, new PlanStep.Batch(key, 1L), Map.of(key, recipe),
                recipe.inputs(), Map.of(), recipe.inputs(), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        return p;
    }

    public static void main(String[] args) {
        for (var mode : args.length == 0 ? new String[]{"control", "entry", "second", "archive"} : args)
            run(mode);
    }

    private static void run(String mode) {
        var p = make("X");
        boolean archive = mode.equals("archive") || mode.equals("second");
        if (archive) p = p.withAlternatives(List.of(make("Y")));
        long capacity = 65536;
        var b = new PlanningBudget(0, 65536, capacity, () -> false, System::nanoTime);
        long hold = capacity - switch (mode) {
            case "entry" -> 640L;
            case "second" -> 833L + 640;
            case "archive" -> 833L + 833 + 32;
            case "control" -> capacity;
            default -> throw new IllegalArgumentException(mode);
        };
        boolean faulted = false;
        b.reserve(hold);
        try (var rebasing = new RefillDeficitNormalization<>(p, Map.of(), Set.of(), false, b)) {
            try {
                while (!rebasing.step()) {}
            } catch (PlanningBudget.Exhausted fault) {
                if (fault.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw fault;
                faulted = true;
            } finally {
                b.release(hold);
            }
            if (faulted != (hold > 0)) throw new AssertionError("missed injection");
            if (faulted && !archive && rebasing.result() != null)
                throw new AssertionError("partially imported primary escaped");
            while (!rebasing.step()) {}
            var q = rebasing.result();
            System.out.println(mode + " bill=" + q.missing() + " alternatives=" + q.alternatives().stream().map(GraphPlan::missing).toList());
            if (q.feasible() || !q.missing().equals(Map.of("X", 1L)))
                throw new AssertionError("retry lost X");
            if (archive && (q.alternatives().size() != 1 || !q.alternatives().get(0).missing().equals(Map.of("Y", 1L))))
                throw new AssertionError("retry lost Y or installed duplicate");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leak");
    }
}
