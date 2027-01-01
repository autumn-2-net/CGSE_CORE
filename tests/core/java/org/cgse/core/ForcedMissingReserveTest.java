// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

import static org.cgse.core.CountProof.Verdict.*;

/** The target has no admitted producer. Expanding a mandatory reserve
 * must not spend a nonexistent manufacturing credit on T -> S. */
public final class ForcedMissingReserveTest {
    private static final long WORK = 12_000, BYTES = 48L << 20;
    private static final GraphRecipe<String> DRAIN = new GraphRecipe<>("drain", "drain",
            List.of(new GraphRecipe.Slot<>("T", 3)), Map.of("S", 2L));
    private static final GraphRecipe<Integer> MAKE = new GraphRecipe<>("r0", "r0",
            List.of(new GraphRecipe.Slot<>(2, 3, 0)), Map.of(0, 1L));
    private static final Map<String, Long> RESERVE = Map.of("S", 1L);
    private static final List<GraphRecipe<Integer>> CYCLE = List.of(MAKE, new GraphRecipe<>("r1", "r1",
            List.of(new GraphRecipe.Slot<>(0, 3, 0)), Map.of(2, 2L)));

    private static void check(boolean test, Object reason) {
        if (!test) throw new AssertionError(reason);
    }

    private static PlanningBudget account(long amount) {
        return new PlanningBudget(0, amount, amount, 8192, BYTES, () -> false, System::nanoTime);
    }

    private static void absent(PlanningSnapshot<String> value) {
        if (value.plan() != null) throw new AssertionError("Unexpected word " + value.plan().patternTimes() +
                " bill=" + value.plan().missingExact() + " status=" + value.plan().status());
        check(value.receipt() == null && value.originalReceipt() == null && !value.status().originalInfeasible(), value);
    }

    private static void forced(GraphCompiler<String> compiler, GraphMode mode, Map<String,Long> stock,
                               boolean preserve, boolean preview, long work, GraphPlan<String> prior) {
        var b = account(work);
        var journal = new CountProof.Journal(1 << 20);
        b.proofJournal(journal);
        var run = new GraphPlanningWork<>(compiler, "T", 3, stock, Set.of(), RESERVE, preserve, true, b, mode)
                .catalysts(CatalystPolicy.MINIMAL).missingPreview(preview);
        if (prior != null) run.reuseCandidate(prior);
        try {
            try {
                while (!run.step()) {
                    absent(run.latest());
                    check(journal.root() == null && journal.executions().isEmpty(), "Diagnostic entered journal");
                }
            } catch (PlanningBudget.Exhausted stop) {
                check(work < WORK, stop);
                long used = b.nodes();
                run.limited(stop);
                check(b.nodes() == used, "Search continued after stop");
            }
            var p = run.result();
            check(!p.status().executable() && p.initialExact().isEmpty() && p.missingExact().isEmpty() &&
                    p.alternatives().isEmpty() && p.patternTimesExact().isEmpty() &&
                    p.seedOptimality() == null && p.refillOptimality() == null, p);
            if (work == WORK) {
                check(p.status().unresolved() &&
                p.status().model() == (mode == GraphMode.FULL ? PlanningStatus.Model.COMPLETE : PlanningStatus.Model.RESTRICTED), p.status() + " " + b.diagnostics());
            }
            check(p.status().proof() != PlanningStatus.Proof.INFEASIBLE && !run.originalProofComplete(), p);
            absent(run.latest());
            check(journal.root() == null && journal.executions().isEmpty(),
                    "Diagnostic entered the proof journal");
            check(run.limited(new PlanningBudget.Exhausted()) == p, "Terminal status changed");
        } finally { run.close(); }
        absent(run.latest());
        check(b.reservedBytes() == 0 && compiler.cacheMetrics().activeSearches() == 0, "Unreleased graph work");
    }

    private static GraphPlan<String> ordinary(GraphCompiler<String> compiler, GraphMode mode) {
        var b = account(WORK);
        var task = new GraphPlanningWork<>(compiler, "T", 3, Map.of("T", 3L, "S", 1L),
                Set.of(), RESERVE, false, false, b, mode);
        try {
            while (!task.step()) {}
            var p = task.result();
            check(p.status().executable() && p.patternTimesExact().isEmpty(), p);
            PlanVerifier.verify(p);
            return p;
        } finally {
            task.close();
            check(b.reservedBytes() == 0, "Stock delivery leaked");
        }
    }

    private static void capture(GraphMode mode) {
        var input = new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("T", 3), null, false)));
        var recipe = new CapturedRecipe<>(List.of(input), List.of(new CapturedRecipe.Amount<>("S", 2)), true, false);
        var c = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("drain", "drain", recipe)), true);
        var b = account(WORK);
        try (var task = c.begin("T", 3, Map.of(), Set.of(), RESERVE, false, true, b)
                .graphMode(mode).conditionalPreviews(true)) {
            var goal = task.proofTarget(WORK, BYTES);
            while (!task.step()) check(task.latest().plan() == null, task.latest());
            var x = task.latest();
            check(x.plan() == null && x.receipt() == null, x);
            var replay = CapturedProof.verifyAgainst(task.certificate(WORK, BYTES), goal, WORK, BYTES);
            check(replay.anchored() && replay.coverage() == VERIFIED && replay.execution() == INCOMPLETE &&
                    replay.conditional() == INCOMPLETE && replay.evidence() == VERIFIED, replay);
            if (mode == GraphMode.FULL)
                check(x.status().originalInfeasible() && x.originalReceipt() != null &&
                        replay.checked().equals(Set.of(CapturedProof.Claim.ORIGINAL_INFEASIBLE)), replay);
            else check(!x.status().originalInfeasible() && x.originalReceipt() == null && replay.checked().isEmpty(), replay);
        }
        check(b.reservedBytes() == 0, "Captured proof leaked");
    }

    private static void reduced() {
        // Seed 2423. With these keys and this order the ordinary domain
        // retains r1 but removes r0. Preserve the FULL compiler for reuse.
        var graph = new GraphCompiler<>(CYCLE);
        var b = account(WORK);
        var cut = new GraphPlanningWork<>(graph, 0, 3, Map.of(1, 2L, 3, 1L), Set.of(), Map.of(2, 1L),
                false, true, b, GraphMode.ACYCLIC).missingPreview(true);
        try {
            while (!cut.step()) check(cut.latest().plan() == null && !cut.latest().status().originalInfeasible(), cut.latest());
            check(cut.result().status().model() == PlanningStatus.Model.RESTRICTED &&
                    cut.result().missingExact().isEmpty() && cut.latest().plan() == null &&
                    !cut.latest().status().originalInfeasible() && cut.latest().receipt() == null, cut.latest());
        } finally { cut.close(); }
        check(b.reservedBytes() == 0, "Ordinary work leaked");
        var c = account(WORK);
        var task = new GraphPlanningWork<>(graph, 0, 3, Map.of(2, 10L), Set.of(), Map.of(2, 1L),
                false, true, c, GraphMode.FULL);
        try {
            while (!task.step()) {}
            var p = task.result();
            check(p.status().executable() && p.patternTimes().equals(Map.of("r0", 3L)) &&
                    !task.latest().status().originalInfeasible(), p);
            PlanVerifier.verify(p);
        } finally { task.close(); }
        check(c.reservedBytes() == 0, "Cross-domain execution leaked");
    }

    public static void main(String[] args) {
        if (args.length == 0 || args[0].equals("cycle")) reduced();
        for (var mode : GraphMode.values()) {
            if (args.length > 0 && !args[0].equals(mode.name())) continue;
            var compiler = new GraphCompiler<>(List.of(DRAIN));
            for (boolean preview : List.of(true, false)) for (boolean preserve : List.of(false, true))
                for (var stock : List.of(Map.<String,Long>of(), Map.of("T", 7L)))
                    for (long cost : new long[]{WORK, 1, 2, 4, 8, 16, 32, 64, 128})
                        forced(compiler, mode, stock, preserve, preview, cost, null);
            var previous = ordinary(compiler, mode);
            forced(compiler, mode, Map.of("T", 3L, "S", 1L), false, true, WORK, previous);
            capture(mode);
        }
    }
}
