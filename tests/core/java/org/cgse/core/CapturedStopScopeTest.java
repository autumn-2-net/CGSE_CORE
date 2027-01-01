// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

/** Interrupt a live restricted support before its last compilation debit.
 * No new loans are allowed. Only a complete FULL request can prove a shortage. */
public final class CapturedStopScopeTest {
    private static CapturedCatalog<String> capture(boolean complete) {
        var slot = new CapturedRecipe.Input<>(1, List.of(
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("red", 1), null, false),
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("green", 1), null, false)));
        var recipe = new CapturedRecipe<>(List.of(slot), List.of(new CapturedRecipe.Amount<>("part", 1)), true, false);
        return new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)), complete);
    }

    public static void main(String[] args) {
        for (var mode : GraphMode.values()) {
            long prefix = lastCompilationPrefix(mode);
            for (String name : args.length == 0 ? new String[]{"handoff", "unknown", "inline"} : args) {
                run(name, mode, false, prefix);
                run(name, mode, true, prefix);
            }
        }
    }

    private static long lastCompilationPrefix(GraphMode mode) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        // An incomplete catalog stops after the support, avoiding charges
        // for a full-domain proof that only the complete catalog may issue.
        try (var w = capture(false).begin("part", 1, Map.of(), false, true, b)
                .graphMode(mode).conditionalPreviews(false)) {
            long last = -1;
            boolean done;
            do {
                long before = b.compilationWork();
                done = w.step();
                if (b.compilationWork() > before) last = before;
            } while (!done);
            if (last <= 0) throw new AssertionError("No interruptible compilation");
            return last;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Reference leaked memory");
        }
    }

    private static void run(String test, GraphMode mode, boolean complete, long prefix) {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        try (var w = capture(complete).begin("part", 1, Map.of(), false, true, b).graphMode(mode).conditionalPreviews(false)) {
            while (b.compilationWork() < prefix) {
                if (w.step()) throw new AssertionError("No live search interval");
            }
            if (w.coverage().complete() || w.originalProofComplete() || w.latest().plan() != null)
                throw new AssertionError("Unexpected paid or complete support");
            var wanted = PlanningStatus.stopped(PlanningStatus.Stop.SEARCH_LIMIT);
            switch (test) {
                case "handoff" -> w.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT));
                case "inline" -> {
                    b.compilationCharge(b.remainingCompilationWork());
                    while (!w.step()) {}
                    if (b.lastObservedLimit() != PlanningStatus.Stop.SEARCH_LIMIT) throw new AssertionError("No compilation stop");
                }
                case "unknown" -> {
                    wanted = complete && mode == GraphMode.FULL ? PlanningStatus.infeasible() : PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE);
                    while (!w.step()) {}
                }
                default -> throw new IllegalArgumentException(test);
            }
            var answer = w.result();
            var plan = answer.plan();
            System.out.println(test + " " + mode + " " + plan.status() + " " + b.failureDetail());
            boolean proved = wanted.proof() == PlanningStatus.Proof.INFEASIBLE;
            var replay = CapturedProof.verifyAgainst(w.certificate(100_000, 1 << 20),
                    w.proofTarget(100_000, 1 << 20), 100_000, 1 << 20);
            if (answer.coverage().complete() || w.originalProofComplete() != proved || w.latest().status().originalInfeasible() != proved ||
                    replay.checked().contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE) != proved || !plan.missingExact().isEmpty()
                    || plan.status().executable() || plan.status().stop() != wanted.stop() || plan.status().proof() != wanted.proof()) throw new AssertionError("Wanted " + wanted);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked reservation " + b.reservedBytes());
    }
}
