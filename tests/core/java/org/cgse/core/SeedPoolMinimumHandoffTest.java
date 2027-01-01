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
        if (p == null || p.status().executable() || !p.target().equals("goal") || p.amount() != 5 ||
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

    private static GraphPlan<String> receipt(GraphPlan<String> archive) {
        if (archive == null) return null;
        // Shell and tool invoices are incomparable. Within the tool invoice
        // an unannotated order cannot replace a paid startup certificate.
        var words = new ArrayList<GraphPlan<String>>();
        words.add(archive);
        words.addAll(archive.alternatives());
        GraphPlan<String> selected = null;
        for (var word : words) {
            if (!word.missingExact().equals(BILL) || !word.seeds().equals(Map.of("tool", 1L))) continue;
            var proof = word.seedOptimality();
            if (proof != null && proof.cardinalityProven() && proof.quantitiesParetoProven()) return word;
            if (selected == null || proof != null && proof.cardinalityProven()) selected = word;
        }
        return selected;
    }

    private static void checkChild(GraphCompiler<String> compiler, GraphPlan<String> paid, boolean force) {
        var b = fresh();
        var published = new ArrayList<GraphPlan<String>>();
        try (var child = new SeedPortfolio<>(compiler, paid, Map.of(), Map.of(), Set.of(), Set.of(), force, b)) {
            child.publishTo(published::add);
            boolean done;
            do {
                done = child.step();
                var current = child.result();
                if (current.seedOptimality() == null) continue;
                if (published.stream().noneMatch(p -> PlanRetention.sameWitness(p, current) &&
                        current.seedOptimality().equals(p.seedOptimality())))
                    throw new AssertionError("Child proof not relayed at its own paid boundary");
            } while (!done);
            check(receipt(child.result()), compiler, force);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Seed child leaked");
    }

    private static void run(boolean force, boolean reverse, PlanningStatus.Stop stop, boolean quantities) {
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
            long seen = -1;
            while (!w.step()) {
                var snapshot = w.latest();
                if (snapshot.revision() == seen) continue;
                seen = snapshot.revision();
                var p = receipt(snapshot.plan());
                if (paid && p == null) throw new AssertionError("Lost the paid startup invoice");
                if (p == null) continue;
                if (!paid && stop == null) checkChild(compiler, p, force);
                paid = true;
                var next = p.seedOptimality();
                if (proof != null && (next == null || !next.cardinalityProven() ||
                        proof.quantitiesParetoProven() && !next.quantitiesParetoProven()))
                    throw new AssertionError("Publication lost a seed proof");
                if (next == null || !next.cardinalityProven()) continue;
                proof = next;
                if (stop == null || quantities && !proof.quantitiesParetoProven()) continue;
                var interrupted = receipt(TerminalBillHandoffTest.cut(w, b, stop == PlanningStatus.Stop.MEMORY_LIMIT));
                if (!PlanRetention.sameWitness(interrupted, p) || !proof.equals(interrupted.seedOptimality()))
                    throw new AssertionError("Interrupted handoff changed the paid proof");
                check(interrupted, compiler, force);
                if (!w.originalProofComplete()) throw new AssertionError("Lost original-stock proof");
                return;
            }
            var result = receipt(w.result());
            check(result, compiler, force);
            if (!w.originalProofComplete() || !result.seedOptimality().quantitiesParetoProven())
                throw new AssertionError("Incomplete finished proof");
            if (stop != null) throw new AssertionError("No live seed-proof publication to interrupt");
        } finally {
            w.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Leak " + b.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (boolean force : List.of(false, true)) for (boolean reverse : List.of(false, true)) {
            run(force, reverse, null, true);
            for (var stop : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.MEMORY_LIMIT)) {
                run(force, reverse, stop, false);
                run(force, reverse, stop, true);
            }
        }
    }
}
