// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Set;

/**
 * Checks a captured stock layer or first production in a full domain. The
 * original-stock cut is independent of a quote or a reconstructed schedule.
 * An empty path without exhaustive coverage only ends this particular probe.
 */
final class GraphOpening<K> implements AutoCloseable {
    enum Query {
        PRICE("graph.opening.price"), FIRST("graph.opening.first"), METERED("graph.opening.metered");
        final String id;
        Query(String id) { this.id = id; }
    }
    enum Outcome { NO_QUOTE, STOCK_BLOCKED, FIRST_BLOCKED, PROPOSAL, VERIFIED_PERIOD, MINIMUM_DEBT }

    private final GraphCompiler<K> compiler;
    private final GraphCompiler.Compiled<K> graph;
    private final CapturedBounds.Order<K> order;
    private final boolean preserve, preview;
    private final long started;
    private final PlanningBudget budget;
    private final Query query;
    private CapturedStockFrontier<K> frontier;
    private FirstProduction<K> first;
    private boolean firstBlocked;
    private RegenerativePeriod<K> period;
    private AllocationSearch.Candidate<K> assembled;
    private Iterator<CapturedFlowAllocation.Variant> path;
    private Map<String, GraphRecipe<K>> bindings;
    private long pathBytes;
    private Outcome outcome;

    static <K> GraphOpening<K> begin(Query query, GraphCompiler<K> compiler, GraphCompiler.Compiled<K> graph,
                                     CapturedBounds.Order<K> order, boolean preserve, boolean preview,
                                     long started, PlanningBudget budget) {
        if (compiler.mode() != GraphMode.FULL || !order.force() || !order.required().isEmpty()
                || query != Query.FIRST && !order.external().isEmpty() || query == Query.PRICE && !preview
                || !budget.algorithmEnabled(query.id)) return null;
        var task = new GraphOpening<>(query, compiler, graph, order, preserve, preview, started, budget);
        try (var scope = budget.algorithm(query.id)) {
            switch (query) {
                case PRICE -> task.frontier = CapturedStockFrontier.priced(compiler, order.target(), order.amount(),
                        order.stock(), budget);
                case FIRST -> task.first = FirstProduction.begin(compiler, order.target(), order.stock(),
                        order.external(), Set.of(), budget);
                case METERED -> task.frontier = CapturedStockFrontier.metered(compiler, order.target(), order.amount(),
                        order.stock(), budget);
            }
            return task.frontier == null && task.first == null ? null : task;
        }
    }

    private GraphOpening(Query query, GraphCompiler<K> compiler, GraphCompiler.Compiled<K> graph,
                         CapturedBounds.Order<K> order, boolean preserve, boolean preview,
                         long started, PlanningBudget budget) {
        this.query = query;
        this.compiler = compiler;
        this.graph = graph;
        this.order = order;
        this.preserve = preserve;
        this.preview = preview;
        this.started = started;
        this.budget = budget;
    }

    boolean stockExhausted() { return firstBlocked || frontier != null && frontier.stockExhausted(); }
    Outcome outcome() { return outcome; }
    AllocationSearch.Candidate<K> assembly() { return period == null ? assembled : period.assembly(); }
    GraphPlan<K> proposal() { return period != null ? period.result() : assembled == null ? null : assembled.plan; }
    boolean owns(GraphPlan<K> plan) { return plan != null && proposal() == plan; }

    TaskState advance() {
        if (outcome != null) return TaskState.FINISHED;
        try (var scope = budget.algorithm(query.id)) {
            return query == Query.FIRST ? checkFirst() : checkPath();
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw stop;
            return finish(firstBlocked ? Outcome.FIRST_BLOCKED : Outcome.NO_QUOTE);
        }
    }

    private TaskState checkFirst() {
        if (period == null) {
            if (!first.step()) return TaskState.RUNNABLE;
            firstBlocked = first.blocked();
            if (firstBlocked && !preview) return finish(Outcome.STOCK_BLOCKED);
            period = RegenerativePeriod.tryBegin(compiler, graph, first.anchor(),
                    order.target(), order.amount(), order.stock(), order.external(), preserve, firstBlocked, budget, started);
        }
        if (period != null) {
            if (!period.step()) return TaskState.RUNNABLE;
            if (period.result() != null) return finish(Outcome.VERIFIED_PERIOD);
        }
        return finish(firstBlocked ? Outcome.FIRST_BLOCKED : Outcome.NO_QUOTE);
    }

    private TaskState checkPath() {
        if (assembled == null) {
            if (path == null) {
                if (!frontier.step()) return TaskState.RUNNABLE;
                if (frontier.path().isEmpty()) return finish(frontier.meteredExhausted()
                        ? Outcome.STOCK_BLOCKED : Outcome.NO_QUOTE);
                long bytes = 512L + 256L * frontier.path().size();
                if (!budget.tryReserve(bytes)) return finish(Outcome.NO_QUOTE);
                pathBytes = bytes;
                path = frontier.path().iterator();
                bindings = new LinkedHashMap<>();
            }
            while (path.hasNext()) {
                budget.compilationCharge(1);
                var recipe = compiler.catalog().get(path.next().entry());
                bindings.put(recipe.id(), recipe);
                if (path.hasNext() && !budget.continueTurn()) return TaskState.RUNNABLE;
            }
            assembled = new AllocationSearch.Candidate<>(frontier.steps(), bindings, order.target(), order.amount(),
                    order.stock(), order.required(), order.external(), preserve, order.force(), true, budget, started,
                    compiler.mode()).startupCatalog(compiler.verificationCatalog(), Set.of());
        }
        if (!assembled.step()) return TaskState.RUNNABLE;
        if (assembled.plan == null) return finish(Outcome.NO_QUOTE);
        if (assembled.plan.status().executable()) return finish(Outcome.PROPOSAL);
        return finish(stockExhausted() && assembled.plan.missingExact().equals(frontier.refill())
                ? Outcome.MINIMUM_DEBT : Outcome.NO_QUOTE);
    }

    private TaskState finish(Outcome result) {
        if (result == Outcome.PROPOSAL || result == Outcome.VERIFIED_PERIOD || result == Outcome.MINIMUM_DEBT)
            budget.attribute(proposal(), query.id);
        outcome = result;
        return TaskState.FINISHED;
    }

    @Override public void close() {
        if (period != null) period.close();
        if (first != null) first.close();
        if (assembled != null) assembled.close();
        if (frontier != null) frontier.close();
        period = null;
        first = null;
        assembled = null;
        frontier = null;
        path = null;
        bindings = null;
        budget.release(pathBytes);
        pathBytes = 0;
    }
}
