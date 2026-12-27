// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A certificate for optimal startup quantities is neither available before the final
 * interval closes nor dependent on an extra poll once it has closed. */
public final class SeedProofClosingTest {
    private static final Map<String, Long> STOCK = Map.of("A", 8L);
    private static final GraphRecipe<String> RULE = new GraphRecipe<>("r", "r",
            List.of(new GraphRecipe.Slot<>("A", 8), new GraphRecipe.Slot<>("R", 1)), Map.of("T", 1L, "A", 8L));

    private static SeedOptimization<String> search(PlanningBudget b, boolean fixed) {
        var p = new GraphPlan<>("T", 1, true, new PlanStep.Batch("r", 1),
                Map.of("r", RULE), RULE.inputs(), STOCK, Map.of("R", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        return new SeedOptimization<>(new GraphCompiler<>(List.of(RULE)), p, STOCK, fixed ? STOCK : Map.of(), Set.of(), Set.of(), true, b);
    }

    private static void run(String mode) {
        boolean fixed = mode.equals("fixed");
        boolean early = mode.equals("early");
        boolean window = mode.equals("last") || mode.equals("before");
        long work = 2_000_000;
        if (fixed) {
            var sample = new PlanningBudget(0, work, () -> false);
            try (var probe = search(sample, true)) {
                while (!probe.cardinalityProven() && !probe.step()) {}
                // All fixed quantities equal the mandatory minima. Exactly one
                // interval check is still needed when cardinality closes.
                work = 8L * (sample.nodes() + 2);
            }
            if (sample.reservedBytes() != 0) throw new AssertionError("sample memory");
        }
        var b = new PlanningBudget(0, work, () -> false);
        try (var probe = search(b, fixed)) {
            if (early) {
                if (probe.amountsProven()) throw new AssertionError("unstarted search claims Pareto closure");
                return;
            }
            int n = 0;
            while (true) {
                boolean done = probe.step();
                // For the only recipe, every supply of 4,6 or 7 A is too
                // small to fire. The upper bound of 8 is physically witnessed.
                if (window) n = b.diagnostics().split("result=CLOSED", -1).length - 1;
                if (done || window && n >= (mode.equals("before") ? 2 : 3)) break;
            }
            var p = probe.result();
            var proof = p.seedOptimality();
            System.out.println(mode + " work=" + b.nodes() + " closed=" + n + " proof=" + proof);
            if (window && n != (mode.equals("before") ? 2 : 3)) throw new AssertionError("missed interval");
            if (proof == null || !proof.cardinalityProven() || proof.quantitiesParetoProven() == mode.equals("before") ||
                    !proof.fundedPreview() || proof.baseMaterialTradeoff() || proof.types() != 1 || proof.lowerTypeBound() != 1)
                throw new AssertionError("wrong certificate, scope or transfer point");
            if (p.feasible() || !p.missing().equals(Map.of("R", 1L))) throw new AssertionError("unfunded stock");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"control", "early", "before", "last", "fixed"} : args) run(mode);
    }
}
