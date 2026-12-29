// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.Executors;

/** Cover a paid prelude and a target-funded rotation under the same work grant. */
public final class SeedRotationTest {
    private static GraphRecipe<String> action(String id, Map<String, Long> inputs, Map<String, Long> outputs) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        inputs.forEach((key, count) -> slots.add(new GraphRecipe.Slot<>(key, count)));
        return new GraphRecipe<>(id, id, slots, outputs);
    }

    private static long cycle(boolean viaU, int rotation, long rounds, boolean migrate) throws Exception {
        var press = new GraphRecipe<>("press", "press",
                List.of(new GraphRecipe.Slot<>("R", 8L, 0, false, false),
                        new GraphRecipe.Slot<>("B", 48L, 1, false, false),
                        new GraphRecipe.Slot<>("die", 1L, 2, true, true)),
                Map.of("T", 13L, "die", 1L));
        var rows = new ArrayList<>(List.of(press, action("feed", Map.of("T", 1L), Map.of("X", 1L)),
                action("left", Map.of("X", 1L), Map.of("R", 4L)), action("make", Map.of("T", 1L), Map.of("Y", 1L)),
                action("right", Map.of("Y", 1L), Map.of("B", 12L))));
        if (viaU) {
            rows.add(action("part", Map.of("X", 1L), Map.of("U", 4L)));
            rows.add(action("finish", Map.of("U", 1L), Map.of("R", 1L)));
        }
        Collections.rotate(rows, rotation);
        var stock = Map.of("R", 3L, "B", 48L, "X", 1L, "die", 1L);
        var budget = new PlanningBudget(0, 131072, 131072, 8192, 16L << 20, () -> false, System::nanoTime);
        var worker = migrate ? Executors.newSingleThreadExecutor() : null;
        var solve = new GraphPlanningWork<>(
                new GraphCompiler<>(rows), new String("T"), rounds * 7, stock, true, true, budget)
                            .missingPreview(true);
        try {
            int n = 0;
            while (!(worker != null && (++n & 1) == 1 ? worker.submit(solve::step).get() : solve.step())) {
            }
            var p = solve.result();
            PlanVerifier.verify(p.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(p.fundedForVerification());
            if (!p.missing().equals(Map.of("R", 1L)) || !solve.originalProofComplete())
                throw new AssertionError("Lost verified payment " + p.missing());
            if (rounds == 1) {
                // A single press may also use an acyclic prefix with no seed.
                if (!p.seeds().isEmpty() && !p.seeds().equals(Map.of("R", 1L)) ||
                        p.patternTimesExact().get("press").longValueExact() != 1)
                    throw new AssertionError("Missed a shorter paid word " + p.seeds());
            }
            var certified = new ArrayList<GraphPlan<String>>();
            var traded = new ArrayList<GraphPlan<String>>();
            for (var q : p.alternatives()) {
                PlanVerifier.verify(q.fundedForVerification());
                PlanVerifier.verifyRuntimeInventory(q.fundedForVerification());
                if (!q.missing().equals(Map.of("T", 1L))) continue;
                var c = q.seedOptimality();
                if (!q.seeds().equals(Map.of("T", 1L)) || !Long.valueOf(1L).equals(q.initial().get("die"))
                        || q.patternTimesExact().get("press").longValueExact() != rounds)
                    throw new AssertionError("Incomplete loan " + q.seeds() + " " + c);
                if (c != null && c.cardinalityProven() && c.quantitiesParetoProven()) certified.add(q);
                else traded.add(q);
            }
            if (certified.isEmpty())
                throw new AssertionError("Missed alternate loan " + viaU + " " + rounds + " " + rotation + " "
                        + p.alternatives().size() + " " + budget.diagnostics());
            // A new word using strictly less opening stock may coexist
            // with the proved loan. The certificate stays on its own word.
            for (var option : traded)
                if (certified.stream().noneMatch(proof -> savesOpening(option, proof)))
                    throw new AssertionError("Redundant unproved loan " + option.initial());
        } finally {
            if (worker != null) worker.shutdownNow();
            solve.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked workspace");
        }
        return budget.searchWork();
    }

    private static boolean savesOpening(GraphPlan<String> option, GraphPlan<String> proof) {
        if (option.initialExact().equals(proof.initialExact())) return false;
        for (var entry : option.initialExact().entrySet()) {
            var cap = proof.initialExact().get(entry.getKey());
            if (cap == null || entry.getValue().compareTo(cap) > 0) return false;
        }
        return true;
    }

    private static void interrupted() {
        var recipe = List.of(action("press", Map.of("A", 2L, "B", 2L), Map.of("T", 8L)),
                action("feed", Map.of("T", 1L), Map.of("A", 1L)),
                action("refill", Map.of("T", 1L), Map.of("B", 1L)));
        var rows = Map.of("press", recipe.get(0), "feed", recipe.get(1), "refill", recipe.get(2));
        var opening = recipe.get(0).inputs();
        var stock = Map.of("A", 1L, "B", 2L);
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("press", 1),
                new PlanStep.Batch("feed", 2), new PlanStep.Batch("refill", 2)));
        var plan = new GraphPlan<>("T", 4L, true, word, rows, opening, opening,
                Map.of("A", 1L), GraphPlan.Result.MISSING_INPUT, 0, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        var summary = SequenceSummary.of(word, rows);
        int ended = 0, proposed = 0;
        for (int i = 1; i <= 128; ++i) {
            var budget = new PlanningBudget(0, i, () -> false);
            var funding = new SeedFunding<>(plan, stock, Map.of(), true, false, budget);
            var trial = new SeedRotation<>(plan, stock, Set.of(), budget);
            try {
                var hints = trial.propose(summary, funding, Map.of(), 6);
                if (hints == null || hints.shifted() == null || hints.reduced() == null)
                    throw new AssertionError("Expected two independent proposals");
                if (budget.reservedBytes() != hints.retainedBytes()) throw new AssertionError("Bad transfer");
                budget.release(hints.retainedBytes());
                proposed++;
            } catch (PlanningBudget.Exhausted exhausted) {
                ended++;
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Interrupted rotation leak");
        }
        if (ended == 0 || proposed == 0) throw new AssertionError("Missed boundary");
    }

    public static void main(String[] args) throws Exception {
        interrupted();
        for (boolean multiple : List.of(true, false))
            for (long rounds : new long[] {1, 2, 3, (1L << 35) + 7})
                for (int i = 0; i < (multiple ? 7 : 5); i++) {
                    long w = cycle(multiple, i, rounds, false);
                    if (i == 0 && w != cycle(multiple, i, rounds, true)) throw new AssertionError("Cross-thread work");
                }
    }
}
