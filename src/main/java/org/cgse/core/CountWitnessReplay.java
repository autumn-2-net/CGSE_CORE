// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.LinkedHashMap;

/**
 * One proposed physical word and its verification receipt. No search, pricing
 * or domain closure takes place here. The owner can retry a different word for
 * the same counts even after a rejected replay. The live schedule, if any,
 * continues to own its word until terminal feedback.
 */
final class CountWitnessReplay<K> implements AutoCloseable {
    enum Result { VERIFIED, REJECTED, OUT_OF_RANGE, NO_WORKSPACE }

    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final int seedCount;
    private AllocationSearch.Candidate<K> assembling;
    private PlanVerification<K> verifying;
    private long assemblyMemory, programEdges;
    private Result result;

    CountWitnessReplay(IntegerCountBranch<K> branch) {
        model = branch.model;
        budget = branch.budget;
        seedCount = branch.seeds.size();
    }

    // The owner attaches this cursor before calling open. An interruption
    // while constructing the catalog or acquiring fold storage remains owned.
    void open(IntegerCountBranch<K> branch, PlanStep witness, CountProgramSummaries<K> programs,
              boolean lifted) {
        var recipes = new LinkedHashMap<String, GraphRecipe<K>>();
        long estimate = 0;
        for (int i = 0; i < model.recipes.size(); i++) {
            var recipe = model.recipes.get(i);
            recipes.put(recipe.id(), recipe);
            if (lifted) estimate = CountBranchWorkspace.include(estimate, branch.counts[i]);
        }
        assembling = new AllocationSearch.Candidate<>(witness, recipes, branch.target, branch.amount,
                branch.stock, branch.seeds, branch.external, branch.preserve, branch.force,
                false, budget, branch.started, model.graphMode);
        if (model.verificationRecipes != null)
            assembling.startupCatalog(model.verificationRecipes, model.verificationExcluded);
        assembling.sharedSummaries = programs;
        long opening = CountBranchWorkspace.opening(estimate, assembling.witness,
                CountBranchWorkspace.model(model, branch.current.size()));
        if (cover(opening)) prepareAssemblyStep();
    }

    String service() { return verifying == null ? "count_assemble" : "count_verify"; }
    boolean folded() { return assembling != null && assembling.summary != null && verifying == null; }
    Result result() { return result; }
    GraphPlan<K> plan() { return result == Result.VERIFIED ? assembling.plan : null; }
    SequenceSummary<K> verifiedSummary() {
        if (verifying != null) return verifying.summary();
        if (result != Result.VERIFIED && result != Result.OUT_OF_RANGE)
            throw new IllegalStateException("Verification incomplete");
        return assembling.summary;
    }
    long reservation() { return assemblyMemory; }
    long retained() { return CountBranchWorkspace.retained(assembling, programEdges); }
    void detachReservation() { assemblyMemory = 0; }

    TaskState advance() {
        if (result != null) return TaskState.FINISHED;
        if (verifying != null) {
            if (verifying.step()) verified();
        } else if (!assembling.step()) prepareAssemblyStep();
        else if (assembling.plan == null) result = Result.REJECTED;
        else {
            verifying = assembling.pendingReplay();
            if (verifying == null) verified();
        }
        if (result != null) return TaskState.FINISHED;
        return budget.yieldRequested() ? TaskState.YIELDED : TaskState.RUNNABLE;
    }

    private void verified() {
        // Width was checked while folding the exact initial amounts. The
        // final receipt must not depend on a post-verification budget check.
        result = assembling.initialBeyondLong ? Result.OUT_OF_RANGE : Result.VERIFIED;
    }

    // Follow the existing identity traversal. Account for every outgoing
    // edge of each parent once, before its children are put on the deque.
    // No second walk or late reservation after physical verification.
    private void prepareAssemblyStep() {
        if (assembling.summary != null) return;
        long nodes = assembling.collected.size();
        long pending = assembling.collecting.size();
        PlanStep next = assembling.collecting.peek();
        if (next != null) {
            long edges = 0;
            if (next instanceof PlanStep.Sequence sequence && !assembling.collected.contains(next))
                edges = sequence.children().size();
            else if (next instanceof PlanStep.Repeat && !assembling.collected.contains(next)) edges = 1;
            programEdges += edges;
            pending += edges - 1;
            nodes++;
        }
        int frames = assembling.computation == null ? 0 : assembling.computation.activeFrames();
        cover(CountBranchWorkspace.additional(model, seedCount, nodes, programEdges, pending, frames));
    }

    // Opening estimates, collection and replay share a single reservation.
    private boolean cover(long extra) {
        if (extra <= assemblyMemory) return true;
        if (!budget.tryReserve(extra - assemblyMemory)) {
            result = Result.NO_WORKSPACE;
            close();
            return false;
        }
        assemblyMemory = extra;
        return true;
    }

    @Override public void close() {
        if (verifying != null) verifying.close();
        verifying = null;
        if (assembling != null) assembling.close();
        assembling = null;
        if (assemblyMemory > 0) budget.release(assemblyMemory);
        assemblyMemory = programEdges = 0;
    }
}
