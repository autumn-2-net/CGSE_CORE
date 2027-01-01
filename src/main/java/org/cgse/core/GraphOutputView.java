// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/**
 * Positive-only startup proposals without one feedback coproduct's supply credit.
 * Removing that credit can expose an ordinary upstream producer that a selected
 * SCC otherwise tries to fund from its own returns. No projected failure or
 * proof is shared: accepted programs are rebuilt with all original outputs.
 */
final class GraphOutputView<K> implements AutoCloseable {
    private record Source<K>(GraphRecipe<K> recipe, GraphSourceRanking.Score score, int order) {}

    private final GraphCompiler<K> compiler;
    private final Map<K, GraphRecipe<K>> selected;
    private final K target;
    private final long amount, started;
    private final Map<K, Long> stock, seeds;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean preserve, force;
    private final CatalystPolicy policy;
    private final PlanningBudget budget;
    private final GraphFeedbackCredits<K> credits;
    private boolean collected;
    private GraphRecipe.ReducedOutputs<K> reducing;
    private GraphRecipe<K> original;
    private long alternativesMemory, graphMemory;
    private final PriorityQueue<Source<K>> alternatives;
    private final GraphSourceRanking.Scoring<K> scoring = new GraphSourceRanking.Scoring<>();
    private GraphSourceRanking<K> ranking;
    private GraphRecipe<K> targetSource, scoringSource;
    private Iterator<GraphRecipe<K>> sources;
    private boolean ordered;
    private int sourceOrder, omissionIndex, next;
    private GraphCompilation<K> compiling;
    private GraphCompiler.Compiled<K> checkedGraph;
    private GraphViewBounds<K> checking;
    private GraphSolve<K> solving;
    private AllocationSearch.Candidate<K> restoring;
    private GraphPlan<K> result;
    private boolean complete;

    boolean attempted() { return next != 0; }

    GraphOutputView(GraphCompiler<K> compiler, GraphCompiler.Compiled<K> graph, K target, long amount,
                    Map<K, Long> stock, Map<K, Long> seeds, Set<K> external, Set<String> excluded,
                    boolean preserve, boolean force, CatalystPolicy policy, PlanningBudget budget, long started) {
        this.compiler = compiler;
        selected = graph.selected();
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.seeds = seeds;
        this.external = external;
        this.excluded = excluded;
        this.preserve = preserve;
        this.force = force;
        this.policy = policy;
        this.budget = budget;
        this.started = started;
        alternatives = new PriorityQueue<>((a, b) -> {
            budget.operation(PlanningBudget.Operation.SCAN, 1);
            int score = a.score().compareTo(b.score());
            return score != 0 ? score : Integer.compare(a.order(), b.order());
        });
        credits = new GraphFeedbackCredits<>(graph, target, budget);
    }

    // Only after the selected binding has failed all trials. With at most
    // one challenger there is no ranking problem and no need to score
    // every supplier in the network.
    private boolean orderSources() {
        if (ordered) return true;
        if (sources == null) {
            var producers = compiler.producers(target);
            if (producers.size() < 2) return ordered = true;
            sources = producers.iterator();
            if (producers.size() > 2 || !selected.containsKey(target))
                ranking = GraphSourceRanking.create(compiler, stock, external, target, force, budget);
        }
        if (ranking != null && !ranking.step()) return false;
        if (scoringSource == null) {
            if (!sources.hasNext()) {
                if (ranking != null) ranking.close();
                ranking = null;
                sources = null;
                return ordered = true;
            }
            budget.charge(1);
            var producer = sources.next();
            if (excluded.contains(producer.id()) || producer == selected.get(target)) return false;
            scoringSource = producer;
            if (ranking != null) scoring.start(target, producer, false, amount, false);
            if (budget.yieldRequested()) return false;
        }
        var score = ranking == null ? new GraphSourceRanking.Score(true, 0, 0) : scoring.step(ranking);
        if (score == null) return false;
        budget.reserve(96);
        alternativesMemory += 96;
        alternatives.add(new Source<>(scoringSource, score, sourceOrder++));
        scoringSource = null;
        return false;
    }

    boolean step() {
        if (complete) return true;
        String failureBefore = budget.failureDetail();
        try {
            budget.checkpoint();
            if (!collected) {
                if (!credits.step()) return false;
                collected = true;
                if (credits.size() == 0) return complete = true;
                return false;
            }
            if (restoring != null) {
                if (!restoring.step()) return false;
                result = restoring.plan;
                if (result != null) {
                    budget.note("output_view", "original_outputs_restored; witness; trials=" + next);
                    complete = true;
                    return true;
                }
                restoring.close();
                restoring = null;
            }
            if (solving != null) {
                if (!solving.step()) return false;
                var plan = solving.result();
                solving.close();
                solving = null;
                if (plan.status().executable()) {
                    // Discard the projected inventory/seed summaries. Rebuild
                    // and verify every prefix against the original recipes,
                    // including the omitted outputs and physical amount limits.
                    var bindings = PlanningInventory.replace(plan.recipes(), original.id(), original);
                    restoring = new AllocationSearch.Candidate<>(plan.steps(), bindings, target, amount, stock,
                            seeds, external, preserve, force, false, budget, started, compiler.mode())
                            .startupCatalog(compiler.mode() == GraphMode.FULL ? compiler.verificationCatalog() : compiler.catalog(), excluded);
                    return false;
                }
            }
            if (checkedGraph != null) {
                if (checking == null)
                    checking = GraphViewBounds.create(checkedGraph, target, amount, stock, seeds, external, force, budget);
                if (checking != null && !checking.step()) return false;
                boolean blocked = checking != null && checking.blocked();
                if (checking != null) checking.close();
                checking = null;
                if (!blocked)
                    solving = new GraphSolve<>(checkedGraph, target, amount, stock, external, seeds, preserve, force,
                            budget, started, policy, stock, compiler.mode()).startupCatalog(compiler.mode() == GraphMode.FULL ? compiler.verificationCatalog() : compiler.catalog(), excluded).scoutRegions();
                else budget.note("output_view", "selected_graph_blocked; trial=" + next + "; no_negative_transfer");
                checkedGraph = null;
                if (!blocked) return false;
            }
            if (compiling != null) {
                if (!compiling.step()) return false;
                var graph = compiling.result();
                long bytes = graph.estimatedBytes();
                budget.reserve(bytes);
                graphMemory += bytes;
                compiling.close();
                compiling = null;
                checkedGraph = graph;
                return false;
            }
            if (reducing == null) {
                budget.release(graphMemory);
                graphMemory = 0;
                original = null;
                if (omissionIndex == credits.size()) {
                    if (!orderSources()) return false;
                    if (alternatives.isEmpty()) return complete = true;
                    targetSource = alternatives.remove().recipe();
                    omissionIndex = 0;
                    return false;
                }
                var credit = credits.get(omissionIndex++);
                original = credit.recipe();
                reducing = new GraphRecipe.ReducedOutputs<>(original, credit.material());
                long bytes = reducing.bytes();
                budget.reserve(bytes);
                graphMemory = bytes;
                next++;
            }
            var reduced = reducing.step(budget);
            if (reduced == null) return false;
            reducing = null;
            var projection = new GraphCompilation.Credit<>(selected, target, targetSource, original, reduced);
            compiling = GraphCompilation.forCredit(compiler, projection, seeds.keySet(), excluded, budget);
            budget.note("output_view", "restricted_credit; trial=" + next + "; no_negative_transfer");
            return false;
        } catch (PlanningBudget.Exhausted failure) {
            if (failure.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw failure;
            budget.failureDetail(failureBefore);
            complete = true;
            return true;
        }
    }

    GraphPlan<K> result() { return result; }

    @Override public void close() {
        if (ranking != null) ranking.close();
        ranking = null;
        alternatives.clear();
        scoring.reset();
        scoringSource = targetSource = original = null;
        reducing = null;
        sources = null;
        if (compiling != null) compiling.close();
        if (checking != null) checking.close();
        if (solving != null) solving.close();
        if (restoring != null) restoring.close();
        compiling = null;
        checking = null;
        checkedGraph = null;
        solving = null;
        restoring = null;
        credits.close();
        budget.release(alternativesMemory + graphMemory);
        alternativesMemory = graphMemory = 0;
        complete = true;
    }
}
