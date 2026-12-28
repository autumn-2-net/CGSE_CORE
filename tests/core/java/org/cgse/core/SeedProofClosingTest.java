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

    private static SeedOptimization<String> search(PlanningBudget b, boolean fixed, boolean window) {
        if (window) {
            // A single A unlocks B in a monotone support relaxation, but
            // the conserved A+B total must reach eight to fire the press.
            var convert = new GraphRecipe<>("c", "c",
                    List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("B", 1L));
            var press = new GraphRecipe<>("p", "p",
                    List.of(new GraphRecipe.Slot<>("B", 8), new GraphRecipe.Slot<>("R", 1)), RULE.outputs());
            var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("c", 8), new PlanStep.Batch("p", 1)));
            var p = new GraphPlan<>("T", 1, true, word, Map.of("c", convert, "p", press), RULE.inputs(), STOCK,
                    RULE.inputs(), GraphPlan.Result.MISSING_INPUT, 0, 0);
            PlanVerifier.verify(p.fundedForVerification());
            return new SeedOptimization<>(new GraphCompiler<>(List.of(convert, press)), p, Map.of(), Map.of(),
                    Set.of(), Set.of(), true, b);
        }
        var p = new GraphPlan<>("T", 1, true, new PlanStep.Batch("r", 1),
                Map.of("r", RULE), RULE.inputs(), STOCK, Map.of("R", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        return new SeedOptimization<>(new GraphCompiler<>(List.of(RULE)), p, STOCK, fixed ? STOCK : Map.of(), Set.of(), Set.of(), true, b);
    }

    // Count the actual intervals including any support trials. The
    // certificate must arrive on the same step as the last closure.
    private static int lastInterval() {
        var b = new PlanningBudget(0, 2_000_000, () -> false);
        try (var probe = search(b, false, true)) {
            int prior = 0;
            while (true) {
                boolean done = probe.step();
                int n = b.diagnostics().split("result=CLOSED", -1).length - 1;
                if (done) {
                    if (n <= 1 || n != prior + 1 || !probe.amountsProven()) throw new AssertionError("late closure");
                    return n;
                }
                prior = n;
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("probe memory");
        }
    }

    private static void run(String mode) {
        boolean fixed = mode.equals("fixed");
        boolean early = mode.equals("early");
        boolean window = mode.equals("last") || mode.equals("before");
        int stop = window ? lastInterval() - (mode.equals("before") ? 1 : 0) : 0;
        long work = 2_000_000;
        if (fixed) {
            var sample = new PlanningBudget(0, work, () -> false);
            try (var probe = search(sample, true, false)) {
                while (!probe.cardinalityProven() && !probe.step()) {}
                // All fixed quantities equal the mandatory minima. Exactly one
                // interval check is still needed when cardinality closes.
                work = 8L * (sample.nodes() + 2);
            }
            if (sample.reservedBytes() != 0) throw new AssertionError("sample memory");
        }
        var b = new PlanningBudget(0, work, () -> false);
        try (var probe = search(b, fixed, window)) {
            if (early) {
                if (probe.amountsProven()) throw new AssertionError("unstarted search claims Pareto closure");
                return;
            }
            int n = 0;
            while (true) {
                boolean done = probe.step();
                // For the two-step press, every supply of 4,6 or 7 A is too
                // small to fire. The upper bound of 8 is physically witnessed.
                if (window) n = b.diagnostics().split("result=CLOSED", -1).length - 1;
                if (done || window && n >= stop) break;
            }
            var p = probe.result();
            var proof = p.seedOptimality();
            System.out.println(mode + " work=" + b.nodes() + " closed=" + n + " proof=" + proof);
            if (window && n != stop) throw new AssertionError("missed interval");
            if (proof == null || !proof.cardinalityProven() || proof.quantitiesParetoProven() == mode.equals("before") ||
                    !proof.fundedPreview() || proof.baseMaterialTradeoff() || proof.types() != 1 || proof.lowerTypeBound() != 1)
                throw new AssertionError("wrong certificate, scope or transfer point");
            if (p.feasible() || !p.missing().equals(window ? RULE.inputs() : Map.of("R", 1L))) throw new AssertionError("unfunded stock");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"control", "early", "before", "last", "fixed"} : args) run(mode);
    }
}
