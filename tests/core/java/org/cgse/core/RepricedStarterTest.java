// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** The same spend word can keep A in the source domain and destroy the sole grow starter here. */
public final class RepricedStarterTest {
    private static final GraphRecipe<String> SAFE = new GraphRecipe<>("safe", "safe",
            List.of(new GraphRecipe.Slot<>("X", 1)), Map.of("T", 1L));
    private static final GraphRecipe<String> SPEND = new GraphRecipe<>("spend", "spend",
            List.of(new GraphRecipe.Slot<>("A", 1), new GraphRecipe.Slot<>("T", 1)), Map.of("T", 2L));
    private static final GraphRecipe<String> GROW = new GraphRecipe<>("grow", "grow",
            List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("A", 2L));
    private static final GraphRecipe<String> SOURCE = new GraphRecipe<>("source", "source",
            List.of(new GraphRecipe.Slot<>("raw", 1)), Map.of("A", 1L));
    private static final List<GraphRecipe<String>> ALL = List.of(SAFE, SPEND, GROW, SOURCE);

    private static Map<String,Long> lost(GraphPlan<String> plan, Map<String,Long> stock,
                                         Set<String> excluded, PlanningBudget budget) {
        var paid = new LinkedHashMap<>(stock);
        plan.missing().forEach((k, n) -> paid.merge(k, n, Math::addExact));
        try (var guard = new SeedStartupGuard<>(ALL, excluded, SequenceSummary.of(plan.steps(), plan.recipes()),
                paid, plan.seeds(), Set.of(), plan.target(), plan.amount(), budget)) {
            while (!guard.step()) {}
            return Map.copyOf(guard.lost());
        }
    }

    private static void run(String mode) {
        boolean preserve = !mode.startsWith("ordinary");
        boolean drain = mode.startsWith("drain");
        boolean funded = !mode.startsWith("unfunded");
        boolean spare = mode.startsWith("spare");
        var prior = Map.of("A", drain || spare ? 2L : 1L);
        var priorExclusions = drain || spare ? Set.of("source") : Set.<String>of();
        var stock = new LinkedHashMap<>(Map.of("A", spare ? 2L : 1L));
        if (funded) stock.put("T", 1L);
        var excluded = mode.startsWith("allowed") ? Set.<String>of() :
                mode.startsWith("raw") ? Set.of("source", "grow") : Set.of("source");
        var primary = new GraphPlan<>("T", 1, preserve, new PlanStep.Batch("safe", 1),
                Map.of("safe", SAFE), Map.of("X", 1L), Map.<String,Long>of(),
                Map.of("X", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var option = new GraphPlan<>("T", 1, preserve, new PlanStep.Batch("spend", 1),
                Map.of("spend", SPEND), Map.of("A", 1L, "T", 1L), Map.<String,Long>of(),
                Map.of("T", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        var b = new PlanningBudget(0, 100_000, 100_000, 8192, 8L << 20, () -> false,
                System::nanoTime, mode.endsWith("Next"));
        var compiler = new GraphCompiler<>(ALL);
        for (var p : List.of(primary, option)) {
            PlanVerifier.verify(p.fundedForVerification());
            if (!lost(p, prior, priorExclusions, b).isEmpty()) throw new AssertionError("Invalid source starter");
            if (mode.startsWith("cold")) continue;
            var source = new RefillWitnessCheck<>(compiler, prior, Set.of(), Map.of(), priorExclusions, true, b);
            try {
                while (!source.step(p)) {}
                if (!source.accepted() || !source.netProduction(p)) throw new AssertionError("Invalid source word");
                p.markNetProductionVerified();
            } finally { source.reset(); }
        }
        var finalLoss = lost(option, stock, excluded, b);
        var expected = excluded.equals(Set.of("source")) && !spare ? Map.of("A", 1L) : Map.<String,Long>of();
        if (!expected.equals(finalLoss)) throw new AssertionError("Guard setup " + finalLoss);
        GraphPlan<String> result;
        var scope = new RefillWitnessCheck<>(compiler, stock, Set.of(), Map.of(), excluded, true, b);
        try (var normalization = new RefillDeficitNormalization<>(primary.withAlternatives(List.of(option)),
                stock, Set.of(), false, b).recheckOptions(scope)) {
            while (!normalization.step()) {}
            result = normalization.result();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked memory");
        if (preserve && !finalLoss.isEmpty()) {
            if (result.feasible() || !result.missing().equals(Map.of("X", 1L)) ||
                    !result.alternatives().isEmpty()) throw new AssertionError("Spent A despite lost starter");
        } else if (!result.feasible() || !result.recipes().containsKey("spend"))
            throw new AssertionError("Lost permitted spend");
    }

    public static void main(String[] args) {
        for (String m : args.length == 0 ? new String[]{"allowed", "spare", "raw", "ordinary",
                "lost", "lostNext", "drain", "drainNext", "cold", "unfunded"} : args) run(m);
    }
}
