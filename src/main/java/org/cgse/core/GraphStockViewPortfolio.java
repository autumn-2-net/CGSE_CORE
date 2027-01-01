// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Demand views and their joint support advance on the same measured service clock. */
final class GraphStockViewPortfolio<K> implements AutoCloseable, PlanningBudget.Reclaimable {

    private final List<GraphStockViewWork<K>> views = new ArrayList<>();
    private final List<AnytimeQueue.Ticket> tickets = new ArrayList<>();
    private final PlanningBudget budget;
    private final AnytimeQueue queue, rankings;
    private final AnytimeQueue.Ticket family;
    private final AnytimeQueue.Ticket support;
    private AnytimeQueue.Ticket indexOwner;
    private GraphRecipeCatalog<K> indexing;
    private long indexingScope;
    private final List<AnytimeQueue.Ticket> indexWaiters = new ArrayList<>();
    private boolean indexDeclined;
    private GraphSourceRanking<K> ranking;
    private GraphSourceRanking<K> localRanking;
    private GraphSourceRanking<K> quantitativeRanking;
    private GraphPlan<K> result;
    private int proposalView = -1;
    private long searchTicks;
    private boolean complete, active, ranked;
    private final GraphSupportNeighborhood<K> neighborhood;

    private static final String SUPPORT = "graph.stock.support";

    static boolean enabled(PlanningBudget budget) {
        if (budget.algorithmEnabled(SUPPORT)) return true;
        for (var variant : GraphStockViewWork.Variant.values())
            if (!variant.consumer() && budget.algorithmEnabled(variant.id)) return true;
        return false;
    }

    GraphStockViewPortfolio(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                            Set<K> external, Map<K, Long> seeds, Set<String> excluded, boolean preserve,
                            boolean force, CatalystPolicy policy, PlanningBudget budget, long started) {
        this.budget = budget;
        queue = new AnytimeQueue(budget);
        rankings = AnytimeQueue.variants(budget);
        support = queue.dormant("joint", SUPPORT);
        neighborhood = support == null ? null : new GraphSupportNeighborhood<>(compiler, target, amount,
                stock, external, seeds, excluded, preserve, force, budget, started);
        for (var variant : GraphStockViewWork.Variant.values()) {
            if (variant.consumer() || !budget.algorithmEnabled(variant.id)) continue;
            addView(new GraphStockViewWork<>(compiler, target, amount,
                    stock, external, seeds, excluded, preserve, force, policy, budget, started, variant,
                    () -> switch (variant.ranking) {
                        case QUANTITY -> {
                            if (quantitativeRanking == null) quantitativeRanking = GraphSourceRanking.createQuantitative(
                                    compiler, stock, external, target, force, budget);
                            yield quantitativeRanking;
                        }
                        case LOCAL -> {
                            if (localRanking == null) localRanking = GraphSourceRanking.createLocal(
                                    compiler, stock, external, target, force, budget);
                            yield localRanking;
                        }
                        case GLOBAL -> {
                            if (ranking == null) ranking = GraphSourceRanking.create(
                                    compiler, stock, external, target, force, budget);
                            yield ranking;
                        }
                        case CANONICAL -> null;
                    }).neighborhood(neighborhood), views.isEmpty());
        }
        family = views.isEmpty() ? null : queue.add("ranked sources");
    }

    // The first enabled view detects whether another ranking could
    // change the assignment. Unused alternatives never start a wait clock.
    private void addView(GraphStockViewWork<K> view, boolean ready) {
        tickets.add(ready ? rankings.add(views.size(), view.serviceId()) :
                rankings.dormant(views.size(), view.serviceId()));
        views.add(view);
    }

    private void retire(int id) {
        if (tickets.get(id) == indexOwner) releaseIndexWaiters();
        tickets.get(id).finish();
        views.get(id).close();
    }

    private void releaseIndexWaiters() {
        // If the cache declined the index, let each guard continue on its own.
        indexDeclined = indexing.startup(budget, indexingScope) == null;
        indexOwner = null;
        indexing = null;
        for (var waiting : indexWaiters) waiting.ready(true);
        indexWaiters.clear();
    }

    void forward(PlanChannel<K> owner, PlanChannel.Scope scope) {
        if (neighborhood != null) neighborhood.forward(owner, scope);
    }

    boolean sharesOrderProofs(OrderProofs<K> proofs) {
        return neighborhood != null && neighborhood.sharesOrderProofs(proofs);
    }

    boolean confirmedInfeasible() { return neighborhood != null && neighborhood.confirmedInfeasible(); }

    boolean step() {
        budget.checkpoint();
        if (complete || result != null) return true;
        if (support != null) support.ready(neighborhood.ready());
        if (family != null) family.ready(rankings.readyPeers() != 0);
        var ticket = queue.select();
        if (ticket == null) return complete = true;
        active = true;
        long before = budget.threadSearchTicks();
        try (var turn = ticket.begin()) {
            if (ticket == support) {
                if (!neighborhood.step()) return false;
                if (neighborhood.confirmedInfeasible()) return complete = true;
                result = neighborhood.result();
                proposalView = -1;
                return result != null;
            }
            return stepRanking();
        } finally {
            searchTicks = add(searchTicks, budget.threadSearchTicks() - before);
            active = false;
        }
    }

    // These are equivalent source orderings on the same search frontier.
    // Their collective service competes once with joint count repair.
    private boolean stepRanking() {
        var ticket = rankings.select();
        try (var turn = ticket.begin()) {
            int id = (int) ticket.key();
            var view = views.get(id);
            boolean refined = view.refined();
            var guard = view.fundedStartup();
            if (guard != null) {
                turn.focus();
                // Do not race the same cold index once per demand view.
                // Each guard still probes and checks its own startup stock.
                var cold = guard.pendingIndex();
                if (cold != null && !indexDeclined) {
                    if (indexOwner == null) {
                        indexOwner = ticket;
                        indexing = cold;
                        indexingScope = guard.pendingScope();
                    } else if (indexOwner != ticket && indexing == cold && indexingScope == guard.pendingScope()) {
                        ticket.ready(false);
                        indexWaiters.add(ticket);
                        return false;
                    }
                }
            }
            boolean finished = view.step();
            if (indexOwner == ticket && (finished || guard == null || guard != view.fundedStartup() || guard.pendingIndex() == null))
                releaseIndexWaiters();
            if (!ranked && (view.rankingUseful() || finished)) {
                ranked = true;
                for (int i = 1; i < tickets.size(); i++) tickets.get(i).ready(true);
            }
            var fork = view.takeFork();
            if (fork != null) addView(fork, true);
            if (!refined && view.refined()) turn.progress();
            if (!finished) return false;
            result = view.result();
            if (result == null) {
                retire(id);
                return false;
            }
            proposalView = id;
            if (budget.tracingAlgorithms() && !budget.hasSource(result)) budget.attribute(result, ticket);
            return true;
        }
    }

    GraphPlan<K> result() {
        return result;
    }

    GraphPlan<K> verifiedSupport() {
        return neighborhood == null ? null : neighborhood.verifiedWitness();
    }

    int proposalView() {
        if (result == null || complete) throw new IllegalStateException("No candidate awaiting validation");
        return proposalView;
    }

    /** Work is already charged to the request; attribute it to the proposing frontier too. */
    void validationTicks(int view, long ticks) {
        if (ticks < 0) throw new IllegalArgumentException("Negative validation work");
        if (complete) return;
        searchTicks = add(searchTicks, ticks);
        if (view >= 0) {
            family.account(ticks);
            tickets.get(view).account(ticks);
            views.get(view).validationTicks(ticks);
        } else support.account(ticks);
    }

    private static long add(long a, long b) {
        return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
    }

    void feedback(CandidateFeedback feedback) {
        if (result == null || complete) throw new IllegalStateException("No portfolio candidate awaiting validation");
        budget.checkpoint();
        budget.note("stock_view", "validation=" + feedback + "; view=" + proposalView + "; work=" + searchWork());
        if (feedback == CandidateFeedback.ACCEPTED) {
            close();
            return;
        }
        if (proposalView >= 0) views.get(proposalView).feedback(feedback);
        else neighborhood.rejectCandidate();
        result = null;
        proposalView = -1;
    }

    long searchWork() { return PlanningBudget.units(searchTicks); }

    IntegerCountSearch<K> takeFullSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                                         Map<K, Long> seeds, Set<K> external, Set<String> excluded,
                                         boolean preserve, boolean force, PlanningBudget budget, long started,
                                         OrderProofs<K> proofs) {
        if (neighborhood == null || complete || active || result != null) return null;
        active = true;
        try {
            return neighborhood.takeFullSearch(compiler, target, amount, stock, seeds, external, excluded,
                    preserve, force, budget, started, proofs);
        } finally { active = false; }
    }

    /** Called only on the thread driving the sibling, before retrying the
     * reservation itself. Never retry a failed step or touch a live handoff. */
    @Override public void trim(long request, PlanningBudget.Pressure level) {
        if (complete || active) return;
        long need = budget.shortage(request);
        if (need <= 0) return;
        if (level == PlanningBudget.Pressure.RETIRE) {
            releaseOptionalViews(request);
            return;
        }
        boolean required = level == PlanningBudget.Pressure.CHECKPOINT;
        if (!required && neighborhood != null) {
            long pages = neighborhood.trimRankings(need);
            if (pages > 0) budget.note("stock_view", "reclaim_pages; bytes=" + pages);
        }
        if (reclaim(quantitativeRanking, request, required)) quantitativeRanking = null;
        if (reclaim(localRanking, request, required)) localRanking = null;
        if (reclaim(ranking, request, required)) ranking = null;
        if (required) for (int i = views.size() - 1; i >= 0 && budget.shortage(request) > 0; i--) {
            if (i != proposalView && views.get(i).compact())
                budget.note("stock_view", "reclaim_checkpoint; view=" + i);
        }
    }

    // Discard only fully reproducible work, and only if it would fund the request.
    private void releaseOptionalViews(long request) {
        long bytes = 0;
        for (int i = 0; i < views.size(); i++) if (i != proposalView) bytes += views.get(i).discardableBytes();
        if (bytes < budget.shortage(request)) return;
        while (budget.shortage(request) > 0) {
            int victim = -1;
            for (int i = 0; i < views.size(); i++) {
                var view = views.get(i);
                if (i == proposalView || view.discardableBytes() == 0) continue;
                if (victim < 0 || view.estimatedRepairCost() > views.get(victim).estimatedRepairCost()) victim = i;
            }
            if (victim < 0) break;
            retire(victim);
            budget.note("stock_view", "reclaim_scout; view=" + victim);
        }
    }

    private boolean reclaim(GraphSourceRanking<K> index, long request, boolean required) {
        if (index == null || budget.shortage(request) == 0) return false;
        if (!required) for (var view : views) if (view.uses(index)) return false;
        for (var view : views) view.detach(index);
        long bytes = index.retainedBytes();
        index.close();
        budget.note("stock_view", "reclaim_ranking; bytes=" + bytes);
        return true;
    }

    @Override
    public void close() {
        complete = true;
        queue.finish();
        rankings.finish();
        for (var view : views) view.close();
        if (ranking != null) ranking.close();
        ranking = null;
        if (localRanking != null) localRanking.close();
        localRanking = null;
        if (quantitativeRanking != null) quantitativeRanking.close();
        quantitativeRanking = null;
        if (neighborhood != null) neighborhood.close();
    }
}
