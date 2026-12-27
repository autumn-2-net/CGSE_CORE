// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Stop after a complete, independently paid option and before the next rebased bill. */
public final class NormalizedArchiveTest {
    private static final List<GraphRecipe<String>> RECIPES = List.of("X","Y","Z").stream()
            .map(id -> new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("T", 1),
                    new GraphRecipe.Slot<>(id, 1)), Map.of("T", 2L))).toList();
    private static final Map<String, Long> CURRENT = Map.of("T", 1L);

    private static void checked(GraphPlan<String> p, Map<String, Long> stock) {
        if (p.feasible() || p.seedOptimality() != null || !p.alternatives().isEmpty())
            throw new AssertionError("Promoted an unproven option");
        var b = new PlanningBudget(0, 65_536, 8L << 20, () -> false, System::nanoTime);
        var replay = new RefillWitnessCheck<>(new GraphCompiler<>(RECIPES), stock, Set.of(), Map.of(), Set.of(), true, b);
        try {
            while (!replay.step(p)) {}
            if (!replay.accepted() || !replay.netProduction(p)) throw new AssertionError("Unjustified " + p.missing());
            p.markNetProductionVerified();
        } finally { replay.reset(); }
        PlanVerifier.verify(p.fundedForVerification());
        if (b.reservedBytes() != 0) throw new AssertionError("Replay leaked");
    }

    private static GraphPlan<String> option(GraphRecipe<String> r, Map<String, Long> stock) {
        var p = new GraphPlan<>("T", 1, false, new PlanStep.Batch(r.id(), 1), Map.of(r.id(), r),
                r.inputs(), Map.of(), stock.isEmpty() ? r.inputs() : Map.of(r.id(),1L),
                r.id().equals("Y") ? GraphPlan.Result.INCOMPLETE_MODEL : GraphPlan.Result.MISSING_INPUT, 0, 0);
        checked(p, stock);
        return p;
    }

    private static void run(String mode) {
        var old = RECIPES.stream().map(r -> option(r, Map.of())).toList();
        var paid = RECIPES.stream().map(r -> option(r, CURRENT)).toList();
        var original = old.get(0).withAlternatives(old.subList(1, 3));
        long bytes = switch (mode) {
            case "before" -> 1_200; // X paid, Y not yet imported.
            case "prefix" -> 1_970; // X and Y paid, insufficient memory for Z.
            case "pack" -> 2_563;   // X,Y,Z paid, old separate archive copy refused.
            default -> 1L << 20;
        };
        var b = new PlanningBudget(0, 65_536, bytes, () -> false, System::nanoTime);
        GraphPlan<String> got;
        boolean stopped = false;
        try (var norm = new RefillDeficitNormalization<>(original, CURRENT, Set.of(), false, b)
                .recheckOptions(new RefillWitnessCheck<>(new GraphCompiler<>(RECIPES),
                        CURRENT, Set.of(), Map.of(), Set.of(), true, b))) {
            try { while (!norm.step()) {} }
            catch (PlanningBudget.Exhausted ex) {
                if (ex.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw ex;
                stopped = true;
            }
            got = norm.result();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Normalization leaked");
        int count = switch (mode) { case "before" -> 1; case "prefix" -> 2; default -> 3; };
        var entries = new ArrayList<GraphPlan<String>>();
        entries.add(got.withAlternatives(List.of()));
        entries.addAll(got.alternatives());
        for (int i=0; i<entries.size(); i++) {
            var p=entries.get(i);
            if (!p.netProductionVerified() || p.steps() != old.get(i).steps()
                    || p.result() != paid.get(i).result() || !p.missing().equals(paid.get(i).missing()))
                throw new AssertionError("Changed request, bill or status: " + p.missing());
            checked(p, CURRENT);
        }
        if (entries.size() != count) throw new AssertionError("Expected "+count+" completed bills, got "+entries.size());
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"whole","before","prefix","pack"} : args) run(mode);
    }
}
