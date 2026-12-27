// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * One tool starts all five batches by restoring a tool after each use.
 * Empty stock cannot start. One shell cannot start either, since restore
 * requires three. The paid one-unit startup bill is uniquely minimal.
 */
public final class SeedPoolMinimumHandoffTest {
    private static final Map<String,BigInteger> BILL = Map.of("tool", BigInteger.ONE);

    private static GraphRecipe<String> rule(String id, String from, long count, Map<String,Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, count)), outputs);
    }

    private static PlanningBudget fresh() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, System::nanoTime);
    }

    private static void check(GraphPlan<String> p, GraphCompiler<String> compiler, boolean force) {
        if (p == null || p.feasible() || !p.target().equals("goal") || p.amount() != 5 ||
                !p.missingExact().equals(BILL) || !p.seeds().equals(Map.of("tool", 1L)) ||
                p.missingBoundary("tool").source() == GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE)
            throw new AssertionError("Lost the checked loan " + (p == null ? null : p.missingExact()));
        var proof = p.seedOptimality();
        if (proof == null || !proof.fundedPreview() || !proof.cardinalityProven() ||
                proof.types() != 1 || proof.lowerTypeBound() != 1)
            throw new AssertionError("Lost the conditional seed proof " + proof);
        var funded = p.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var b = fresh();
        var replay = new RefillWitnessCheck<>(compiler, Map.of(), Set.of(), Map.of(), Set.of(), force, b);
        try {
            while (!replay.step(p)) {}
            if (!replay.accepted()) throw new AssertionError("Wrong billing against empty stock");
            replay.reset();
            while (!replay.step(p, true)) {}
            if (replay.accepted()) throw new AssertionError("Incorrectly accepted as a terminal purchase");
        } finally {
            replay.reset();
        }
        try (var guard = new SeedStartupGuard<>(compiler.verificationCatalog(),
                SequenceSummary.of(p.steps(), p.recipes()), Map.of(), p.seeds(), Set.of(), "goal", 5, b)) {
            while (!guard.step()) {}
            if (!guard.lost().isEmpty()) throw new AssertionError("Lost startup " + guard.lost());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Checker leaked");
    }

    private static void run(boolean force, boolean reverse, PlanningBudget.Limit stop, boolean quantities) throws Exception {
        var rules = new ArrayList<>(List.of(rule("restore", "shell", 3, Map.of("tool", 1L)),
                rule("work", "tool", 1, Map.of("shell", 3L, "part", 1L)),
                rule("deliver", "part", 1, Map.of("goal", 1L))));
        if (reverse) Collections.reverse(rules);
        var compiler = new GraphCompiler<>(rules);
        var b = fresh();
        var w = new GraphPlanningWork<>(compiler, "goal", 5, Map.of(), true, force, b);
        try {
            boolean paid = false;
            GraphPlan.SeedOptimality proof = null;
            while (!w.step()) {
                var p = w.latest().plan();
                if (p == null) continue;
                if (paid && !p.missingExact().equals(BILL)) throw new AssertionError("Published a worse bill");
                if (!p.missingExact().equals(BILL)) continue;
                paid = true;
                var next = p.seedOptimality();
                if (PoolStartupReceiptTest.get(w, "seedOptimization") instanceof SeedPortfolio<?> active) {
                    var child = active.result();
                    if (PlanRetention.sameWitness(child, p) && child.seedOptimality() != null &&
                            !child.seedOptimality().equals(next))
                        throw new AssertionError("Child proof missing at publication");
                }
                if (proof != null && (next == null || !next.cardinalityProven() ||
                        proof.quantitiesParetoProven() && !next.quantitiesParetoProven()))
                    throw new AssertionError("Publication lost a seed proof");
                if (next == null || !next.cardinalityProven()) continue;
                proof = next;
                if (stop == null || quantities && !proof.quantitiesParetoProven()) continue;
                if (stop == PlanningBudget.Limit.SEARCH_LIMIT) b.charge(b.remainingWork());
                long before = b.nodes();
                var interrupted = w.limited(new PlanningBudget.Exhausted(stop));
                if (b.nodes() != before || !proof.equals(interrupted.seedOptimality()))
                    throw new AssertionError("Interrupted handoff changed the paid proof");
                check(interrupted, compiler, force);
                if (!w.originalProofComplete()) throw new AssertionError("Lost original-stock proof");
                return;
            }
            var result = w.result();
            check(result, compiler, force);
            if (!w.originalProofComplete() || !result.seedOptimality().quantitiesParetoProven())
                throw new AssertionError("Incomplete finished proof");
            if (stop != null) throw new AssertionError("No live seed-proof publication to interrupt");
        } finally {
            w.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        for (boolean force : List.of(false, true)) for (boolean reverse : List.of(false, true)) {
            run(force, reverse, null, true);
            for (var stop : List.of(PlanningBudget.Limit.SEARCH_LIMIT, PlanningBudget.Limit.MEMORY_LIMIT)) {
                run(force, reverse, stop, false);
                run(force, reverse, stop, true);
            }
        }
    }
}
