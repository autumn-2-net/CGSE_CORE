// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;

/** Scheduling must resume even if the count proposer never emits that vector again. */
public final class CountScheduleContinuationTest {
    public static void main(String[] args) throws Exception {
        check(resumeWithoutDuplicate(false) == resumeWithoutDuplicate(true), "A worker handoff repeated paid work");
        failedProposalIsNotProof();
        cancellation();
        System.out.println("Count scheduling continuation: no-duplicate resume, worker handoff, exclusive leases, negative scope and cancellation passed");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
    }

    private static RecipeCountModel<String> model(PlanningBudget budget) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < 80; i++) recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                List.of(new GraphRecipe.Slot<>("k" + i, 1)), Map.of("k" + (i + 1), 1L)));
        return RecipeCountModel.create(new GraphCompiler<>(recipes), "k80", 1, Map.of("k0", 1L),
                Map.of(), Set.of(), Set.of(), true, budget);
    }

    private static long resumeWithoutDuplicate(boolean pause) throws Exception {
        var budget = budget();
        try (var model = model(budget);
             var pool = new CountScheduleContinuations<>(model, budget);
             var execution = new CountExecution<>(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "k80", 1, Map.of("k0", 1L),
                     Map.of(), Set.of(), false, true, budget, 0, List.of()).shareSchedules(pool)) {
            BigInteger[] counts = new BigInteger[model.recipes.size()];
            Arrays.fill(counts, BigInteger.ONE);
            var schedule = pool.acquire(counts);
            check(!schedule.step(), "Fixture completed before handoff");
            long spent = budget.searchWork();
            check(pool.retain(schedule), "Unfinished schedule was not retained");
            check(pool.takePending() == schedule && !pool.hasPending() && pool.takePending() == null,
                    "A continuation had two simultaneous owners");
            check(pool.retain(schedule), "Lease could not be returned");
            // Transfer exactly the retained schedule. No other branch produces these counts.
            branch.scheduledCandidate(pool.takePending());
            check(!pool.hasPending(), "Handoff left a duplicate schedule");
            if (pause) {
                var first = new FutureTask<Void>(() -> {
                    branch.run(List.of(), List.of(), List.of(), null, () -> false);
                    return null;
                });
                new Thread(first, "schedule-visitor").start();
                first.get(10, TimeUnit.SECONDS);
                check(branch.state == IntegerCountBranch.State.OPEN && branch.plan == null && !branch.proofContradiction,
                        "Schedule handoff reported a conclusion before the visitor returned");
            }
            BranchTurns.drive(branch);
            var plan = branch.plan;
            check(plan != null && plan.feasible(), "No branch continued the paid schedule: " + budget.diagnostics());
            check(plan.patternTimesExact().size() == 80 && plan.patternTimesExact().values().stream().allMatch(BigInteger.ONE::equals),
                    "Continuation changed recipe counts");
            check(plan.initial().equals(Map.of("k0", 1L)) && budget.searchWork() >= spent, "Initial inventory or work was reset");
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        }
        check(budget.reservedBytes() == 0, "Autonomous schedule leaked");
        return budget.searchWork();
    }

    private static void failedProposalIsNotProof() {
        var budget = budget();
        var recipes = List.of(new GraphRecipe<>("ab", "ab", List.of(new GraphRecipe.Slot<>("a", 1)), Map.of("b", 1L, "goal", 1L)),
                new GraphRecipe<>("ba", "ba", List.of(new GraphRecipe.Slot<>("b", 1)), Map.of("a", 1L)));
        try (var model = RecipeCountModel.create(new GraphCompiler<>(recipes), "goal", 1, Map.of(), Map.of(), Set.of(), Set.of(), true, budget);
             var execution = new CountExecution<>(model, budget);
             var branch = new IntegerCountBranch<>(model, execution, "goal", 1, Map.of(), Map.of(), Set.of(), false, true, budget, 0, List.of())) {
            branch.scheduledCandidate(new CountSchedule<>(model, new BigInteger[] {BigInteger.ONE, BigInteger.ONE}, budget));
            while (branch.state == IntegerCountBranch.State.OPEN)
                branch.run(List.of(), List.of(), List.of(), null, () -> false);
            check(branch.state == IntegerCountBranch.State.UNRESOLVED && branch.plan == null,
                    "A fixed-multiset failure became a domain proof");
            check(branch.learnedChoices.isEmpty() && branch.supportConflicts.isEmpty(), "Optional schedule published negative constraints");
        }
        check(budget.reservedBytes() == 0, "Failed schedule leaked");
    }

    private static void cancellation() {
        for (boolean leased : new boolean[]{false, true}) {
            var budget = budget();
            try (var model = model(budget);
                 var pool = new CountScheduleContinuations<>(model, budget)) {
                BigInteger[] counts = new BigInteger[model.recipes.size()];
                Arrays.fill(counts, BigInteger.ONE);
                check(pool.retain(pool.acquire(counts)), "Failed to park cancellation fixture");
                try (var held = leased ? pool.takePending() : null) {
                    budget.cancel();
                    try {
                        if (held == null) pool.takePending();
                        else while (!held.step()) {}
                        throw new AssertionError("Cancelled work continued");
                    } catch (CancellationException expected) {}
                }
            }
            check(budget.reservedBytes() == 0, "Cancelled queue leaked");
        }
    }

    private static void check(boolean condition, String message) { if (!condition) throw new AssertionError(message); }
}
