// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** A missing seed closes the original arcs. A guarded zero seed count only closes that child. */
public final class CountSupportBranchTest {
    private static GraphRecipe<String> recipe(String name, String input, Map<String, Long> products) {
        return new GraphRecipe<>(name, name, List.of(new GraphRecipe.Slot<>(input, 1)), products);
    }

    public static void main(String[] args) {
        configurationBoundary();
        for (long amount : new long[]{1, 2, 8192, Long.MAX_VALUE}) {
            repair(amount, false, false);
            repair(amount, false, true);
            repair(amount, true, false);
        }
        var rules = List.of(recipe("start", "A", Map.of("B", 1L)),
                recipe("finish", "B", Map.of("T", 1L, "A", 1L)),
                recipe("seed", "ore", Map.of("A", 1L)));
        for (int rotation = 0; rotation < rules.size(); rotation++) {
            var ordered = new ArrayList<>(rules);
            Collections.rotate(ordered, rotation);
            for (boolean open : List.of(false, true))
                for (boolean journal : List.of(false, true))
                    run(new GraphCompiler<>(ordered), open, journal);
        }
    }

    private static void run(GraphCompiler<String> compiler, boolean open, boolean journal) {
        Map<String, Long> stock = open ? Map.of("ore", 1L) : Map.of();
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        if (journal) b.proofJournal(new CountProof.Journal(4L << 20));
        long start = System.nanoTime();
        try (var model = RecipeCountModel.create(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(), false, b)) {
            var selected = model.recipes.stream().map(r -> r.id().equals("seed") ? ZERO : ONE)
                    .toArray(BigInteger[]::new);
            int seed = Arrays.asList(selected).indexOf(ZERO);
            check(seed >= 0, "Missing seed recipe");
            try (var support = new CountSupportSearch<>(model, selected, b)) {
                CountFrontierChecks.finish(b, 1, support::step);
                var exits = open ? Map.of(seed, ONE.negate()) : Map.<Integer, BigInteger>of();
                check(support.result() == CountSupportSearch.Result.CLOSED &&
                        support.cut().terms().equals(exits) && support.cut().upper().equals(ONE.negate()),
                        "Wrong support boundary");
                if (journal) {
                    var entries = b.proofJournal().executions();
                    check(entries.size() == 1 && entries.get(0).inputs().size() == 3 &&
                            entries.get(0).marked().equals(exits.keySet()) &&
                            ExecutionProof.verify(entries.get(0), 1_000_000) == CountProof.Verdict.VERIFIED,
                            "Incomplete original arc replay");
                }
                if (open) {
                    // Replay the certified global exit against the local assumption seed <= 0.
                    // Only the child is inconsistent. No forced stages or synthetic results.
                    var guard = new ExactLinearProgram.Constraint(Map.of(seed, ONE), ZERO);
                    try (var execution = CountExecution.deferred(model, b);
                         var child = new IntegerCountBranch<>(model, execution, "T", 1, stock, Map.of(), Set.of(),
                                 false, false, b, start, List.of(guard))) {
                        var learned = List.of(support.cut());
                        CountFrontierChecks.finish(b, 1, () -> {
                            child.run(learned, List.of(), List.of(), null, () -> false);
                            return child.state != IntegerCountBranch.State.OPEN;
                        });
                        check(child.assumptionsClosed && !child.proofContradiction, "Local guard escaped");
                    }
                }
            }
        }
        check(b.reservedBytes() == 0, "Support or branch leaked");
        try (var owner = new IntegerCountSearch<>(compiler, "T", 1, stock, Map.of(), Set.of(), Set.of(),
                false, false, b, start)) {
            CountFrontierChecks.finish(b, 1, owner::step);
            b.charge(b.remainingWork());
            check(owner.infeasible() != open && (owner.result() != null) == open, "Wrong root scope");
            if (open) {
                PlanVerifier.verify(owner.result());
                PlanVerifier.verifyRuntimeInventory(owner.result());
            }
        }
        check(b.reservedBytes() == 0, "Search leaked");
    }

    // No production can start cold. With one unit of ore the cycle fires
    // once. A self-sustaining prefix can instead be repeated for every order.
    private static void repair(long amount, boolean finite, boolean cold) {
        var a = new GraphRecipe.Slot<>("a", 1);
        var ore = new GraphRecipe.Slot<>("ore", 1);
        var rules = List.of(new GraphRecipe<>("start", "start", finite ? List.of(a, ore) : List.of(a),
                        Map.of("b", 1L)), recipe("finish", "b", Map.of("a", 1L, "part", 1L)));
        Map<String, Long> stock = cold ? Map.of() : Map.of("a", 1L, "ore", 1L);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(4L << 20);
        b.proofJournal(journal);
        try (var model = RecipeCountModel.create(new GraphCompiler<>(rules), "part", amount, stock, Map.of(),
                Set.of(), Set.of(), true, b);
             var arm = CountSupportSearch.allSources(model, b)) {
            CountFrontierChecks.finish(b, 1, arm::step);
            if (cold || finite && amount > 1) {
                check(arm.result() == CountSupportSearch.Result.CLOSED && arm.cut().terms().isEmpty() &&
                        arm.counts() == null && journal.executions().size() == 1 &&
                        ExecutionProof.verify(journal.executions().get(0), 1_000_000) == CountProof.Verdict.VERIFIED,
                        "Missing startup proof or borrowed ore");
            } else {
                check(arm.result() == CountSupportSearch.Result.WITNESS && arm.cut() == null &&
                        journal.executions().isEmpty(), "Lost physical startup");
                var summary = SequenceSummary.of(arm.witness(), Map.of("start", rules.get(0), "finish", rules.get(1)));
                check(summary.delta("part").equals(BigInteger.valueOf(amount)) &&
                        summary.required("a").equals(ONE) && summary.delta("a").signum() == 0 &&
                        summary.required("ore").equals(finite ? ONE : ZERO) &&
                        summary.required("b").signum() == 0, "Invalid physical replay");
                for (var count : arm.counts()) check(count.equals(BigInteger.valueOf(amount)), "Count drift");
            }
        }
        check(b.reservedBytes() == 0, "Recovery leaked");
    }

    private static void configurationBoundary() {
        var input = new GraphRecipe.Slot<>("configuration", 1, 0, true);
        var rule = new GraphRecipe<>("push", "push", List.of(input), Map.of("part", 1L));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime);
        b.proofJournal(new CountProof.Journal(1L << 20));
        // Both items can be made in one physical push. Unit firings would
        // incorrectly consume the configuration twice and prove a shortage.
        try (var model = RecipeCountModel.create(new GraphCompiler<>(List.of(rule)), "part", 2,
                Map.of("configuration", 1L), Map.of(), Set.of(), Set.of(), true, b);
             var arm = CountSupportSearch.allSources(model, b)) {
            check(arm.step() && arm.result() == CountSupportSearch.Result.UNKNOWN &&
                    arm.cut() == null && arm.counts() == null && b.proofJournal().executions().isEmpty(),
                    "A per-push configuration became an impossible word");
        }
        check(b.reservedBytes() == 0, "Configuration refusal leaked");
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
