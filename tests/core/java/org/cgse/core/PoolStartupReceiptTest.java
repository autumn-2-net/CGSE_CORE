// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A single token starts the closed R -> W -> R pool. Neither token is a terminal purchase. */
public final class PoolStartupReceiptTest {
    private static GraphRecipe<String> rule(String id, String key, Map<String, Long> yields) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1)), yields);
    }

    private static GraphCompiler<String> compiler() {
        return new GraphCompiler<>(List.of(rule("collect", "W", Map.of("R", 1L)),
                rule("work", "R", Map.of("X", 1L, "W", 1L)), rule("finish", "X", Map.of("G", 1L))));
    }

    private static void verify(GraphPlan<String> p, GraphCompiler<String> compiler, boolean keep) {
        if (p == null || p.status().executable() || p.amount() != 3 || !p.target().equals("G") || p.preserveSeeds() != keep)
            throw new AssertionError("Wrong order");
        var bill = p.missingExact();
        if (!(bill.equals(Map.of("R", BigInteger.ONE)) || bill.equals(Map.of("W", BigInteger.ONE))) ||
                p.missingBoundary(bill.keySet().iterator().next()).source() ==
                        GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE)
            throw new AssertionError("Wrong startup receipt " + bill);
        var funded = p.fundedForVerification();
        PlanVerifier.verify(funded);
        PlanVerifier.verifyRuntimeInventory(funded);
        var b = TerminalBillHandoffTest.budget();
        var replay = new RefillWitnessCheck<>(compiler, Map.of(), Set.of(), Map.of(), Set.of(), false, b);
        try {
            while (!replay.step(p)) {}
            if (!replay.accepted()) throw new AssertionError("Incorrect billing against empty stock");
        } finally { replay.reset(); }
        if (keep) {
            try (var guard = new SeedStartupGuard<>(compiler.verificationCatalog(), SequenceSummary.of(p.steps(), p.recipes()),
                    Map.of(), p.seeds(), Set.of(), "G", 3, b)) {
                while (!guard.step()) {}
                if (!guard.lost().isEmpty()) throw new AssertionError("Startup obligation lost " + guard.lost());
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Checker leaked");
    }

    private static void checkArchive(GraphPlan<String> plan, GraphCompiler<String> compiler, boolean keep) {
        verify(plan, compiler, keep);
        // Choosing the opposite end of the cycle as primary must not discard the paid R word.
        if (!plan.missingExact().containsKey("R")) {
            var original = plan.alternatives().stream().filter(p -> p.missingExact().equals(Map.of("R", BigInteger.ONE)))
                    .findFirst().orElseThrow(() -> new AssertionError("Lost the one-R startup option"));
            verify(original, compiler, keep);
        }
    }

    private static void checkChild(boolean keep) {
        var compiler = compiler();
        var b = TerminalBillHandoffTest.budget();
        try (var child = new SeriesBatchAllocation<>(compiler, "G", 3, Map.of(), Map.of(), Set.of(),
                false, keep, b, System.nanoTime())) {
            child.allowBill();
            while (!child.step()) {}
            if (!child.minimumShortfall() || !child.hasReturns()) throw new AssertionError("Missing exact pool proof");
            checkArchive(child.result(), compiler, keep);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Child leaked");
    }

    private static void checkOwner(boolean keep, boolean advance, PlanningStatus.Stop limit) {
        var compiler = compiler();
        var b = TerminalBillHandoffTest.budget();
        var w = new GraphPlanningWork<>(compiler, "G", 3, Map.of(), keep, false, b);
        try {
            while (w.latest().plan() == null)
                if (w.step()) throw new AssertionError("No live inventory receipt");
            checkArchive(w.latest().plan(), compiler, keep);
            if (!w.latest().status().originalInfeasible()) throw new AssertionError("Empty inventory cannot start the pool");
            GraphPlan<String> result;
            if (limit == null) {
                while (!w.step()) {}
                result = w.result();
            } else {
                if (advance) w.step();
                result = TerminalBillHandoffTest.cut(w, b, limit == PlanningStatus.Stop.MEMORY_LIMIT);
            }
            checkArchive(result, compiler, keep);
            if (!w.originalProofComplete()) throw new AssertionError("Lost empty-inventory proof");
        } finally {
            w.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Owner leaked");
        }
    }

    public static void main(String[] args) {
        for (boolean keep : List.of(false, true)) {
            checkChild(keep);
            checkOwner(keep, false, null);
            for (boolean advance : List.of(false, true))
                for (var limit : List.of(PlanningStatus.Stop.SEARCH_LIMIT, PlanningStatus.Stop.MEMORY_LIMIT))
                    checkOwner(keep, advance, limit);
        }
    }
}
