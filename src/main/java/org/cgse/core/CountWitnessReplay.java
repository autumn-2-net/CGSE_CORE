// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Map;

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
    private long assemblyMemory;
    private long ports, extraOutputs;
    private Result result;

    CountWitnessReplay(IntegerCountBranch<K> branch) {
        model = branch.model;
        budget = branch.budget;
        seedCount = branch.seeds.size();
    }

    // The owner attaches this cursor before calling open. An interruption
    // while borrowing bindings or acquiring fold storage remains owned.
    void open(IntegerCountBranch<K> branch, PlanStep witness, CountProgramSummaries<K> programs) {
        assembling = new AllocationSearch.Candidate<>(witness, model.closure.bindings(), branch.target, branch.amount,
                branch.stock, branch.seeds, branch.external, branch.preserve, branch.force,
                false, budget, branch.started, model.graphMode);
        if (model.verificationRecipes != null)
            assembling.startupCatalog(model.verificationRecipes, model.verificationExcluded);
        assembling.sharedSummaries = programs;
        prepareAssemblyStep();
    }

    String service() { return verifying == null ? "count_assemble" : "count_verify"; }
    boolean folded() { return assembling != null && assembling.summary != null && verifying == null; }
    // Pricing is advisory. Do not interrupt a verification already in
    // progress, including a forced-production proof inside assembly.
    SummaryComputation.Fold<K> priceBasis() {
        return folded() && result == null && assembling.proposed == null ? assembling.priced : null;
    }
    Map<K, Long> requiredSeeds() { return assembling.requiredSeeds; }
    Result result() { return result; }
    GraphPlan<K> plan() { return result == Result.VERIFIED ? assembling.plan : null; }
    BigInteger executions() {
        if (result != Result.VERIFIED) throw new IllegalStateException("Verification incomplete");
        return assembling.priced.executions();
    }
    SequenceSummary<K> verifiedSummary() {
        if (verifying != null) return verifying.summary();
        if (result != Result.VERIFIED && result != Result.OUT_OF_RANGE)
            throw new IllegalStateException("Verification incomplete");
        return assembling.summary;
    }
    long reservation() { return assemblyMemory; }
    long retained() { return CountBranchWorkspace.retained(assembling, assembling.pendingEdges()); }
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

    // Account for the next materialized shape before the binding visit.
    // Counts include unvisited edges, even when represented by one index.
    private void prepareAssemblyStep() {
        if (assembling.summary != null) return;
        int columns = assembling.used.size();
        var next = assembling.nextNewBinding();
        if (next != null) {
            columns++;
            int outputs = next.executionOutputs().size();
            ports += next.inputs().size() + (long) outputs;
            // At least the producer port by which this recipe was discovered
            // belongs to the closure. Other credits can be outside its rows.
            extraOutputs += Math.max(0, outputs - 1);
        }
        long domain = extraOutputs + model.keys.size() + model.closure.suppliedKeys();
        cover(CountBranchWorkspace.additional(assembling, columns, seedCount + Math.min(ports, domain)));
    }

    // Collection and replay share a single growing reservation.
    private void cover(long extra) {
        if (extra <= assemblyMemory) return;
        if (budget.tryReserve(extra - assemblyMemory)) assemblyMemory = extra;
        else {
            result = Result.NO_WORKSPACE;
            close();
        }
    }

    @Override public void close() {
        if (verifying != null) verifying.close();
        verifying = null;
        if (assembling != null) assembling.close();
        assembling = null;
        if (assemblyMemory > 0) budget.release(assemblyMemory);
        assemblyMemory = 0;
    }
}
