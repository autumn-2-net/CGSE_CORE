// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Joint exact-count search over supports proposed by different demand views. */
final class GraphSupportNeighborhood<K> implements AutoCloseable {

    private final GraphCompiler<K> sourceCompiler;
    private final K target;
    private final long amount, started;
    private final Map<K, Long> stock, seeds;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean preserve, force;
    private final PlanningBudget budget;
    private final Map<String, GraphRecipe<K>> pool = new LinkedHashMap<>();
    private final GraphResidualSources<K> residual;
    private IntegerCountSearch<K> search;
    private PlanChannel<K> owner;
    private PlanChannel.Scope parentScope;
    private boolean admitting, exactSearch, proved;
    private GraphPlan<K> result;
    private int searchedSize, proposals;
    private final PlanningBudget.Meter service = new PlanningBudget.Meter();
    private long memory, declinedAt = -1;
    private boolean running, expanding, expandedSupport, retrySearch;
    private boolean closed;

    GraphSupportNeighborhood(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                             Map<K, Long> seeds, Set<String> excluded, boolean preserve, boolean force, PlanningBudget budget, long started) {
        this.sourceCompiler = compiler;
        this.target = target;
        this.amount = amount;
        this.stock = PlanningInventory.snapshot(stock);
        this.external = Set.copyOf(external);
        this.excluded = Set.copyOf(excluded);
        this.seeds = PlanningInventory.seeds(seeds);
        this.preserve = preserve;
        this.force = force;
        this.budget = budget;
        this.started = started;
        residual = new GraphResidualSources<>(compiler, this.stock, this.external, this.excluded, pool, this::add, budget);
    }

    /** Attach once, before any view can supply a recipe or start a count search. */
    void forward(PlanChannel<K> owner, PlanChannel.Scope scope) {
        Objects.requireNonNull(scope);
        if (!closed && this.owner == owner && parentScope == scope && owner != null) return;
        if (this.owner != null || proposals != 0 || search != null || closed)
            throw new IllegalStateException("Support neighborhood already owned");
        if (owner.latest().requestedAmount() != amount)
            throw new IllegalArgumentException("Support belongs to another quantity");
        this.owner = owner;
        parentScope = scope;
    }

    // A paid word is a source of bindings, not inventory or a proof. Read it
    // on the support ticket, never inside a publication or cleanup callback.
    private long observed;
    private java.lang.ref.WeakReference<PlanStep> prior;
    private Offer incoming;

    private boolean newSupport() {
        var update = owner.latest();
        if (update.revision() == observed) return incoming != null;
        observed = update.revision();
        var plan = update.plan();
        if (update.originalInfeasible() || !PlanRetention.preview(plan) ||
                plan.amount() != amount || !target.equals(plan.target())) {
            releaseIncoming();
        } else if (prior == null || prior.get() != plan.steps()) {
            releaseIncoming();
            prior = new java.lang.ref.WeakReference<>(plan.steps());
            incoming = new Offer(null, null, plan);
        }
        return incoming != null;
    }

    private void releaseIncoming() {
        if (incoming != null) incoming.close();
        incoming = null;
    }

    /** A stock view owns its outgoing cursor until the support has been
     * copied. A receipt borrows no selected graph and checks every binding
     * against this compiler. The receipt's missing keys are hints only. */
    final class Offer implements AutoCloseable {
        private final Map<String, GraphRecipe<K>> recipes;
        private final Map<K, GraphRecipe<K>> selected;
        private final boolean detached;
        private PlanCountComputation index;
        private long held;
        private Set<String> used;
        private Iterator<String> rows;
        private final Iterator<K> missing;
        private Iterator<GraphRecipe<K>> sources;
        private GraphRecipe<K> pending;
        private Iterator<String> consumers;
        private Iterator<K> outputs;

        Offer(GraphCompiler<K> origin, GraphCompiler.Compiled<K> graph, GraphPlan<K> candidate) {
            if (origin != null && (origin != sourceCompiler || graph == null)) throw new IllegalArgumentException("Foreign support compiler");
            detached = origin == null && owner != null;
            recipes = graph == null ? candidate.recipes() : graph.recipes();
            selected = graph == null ? Map.of() : graph.selected();
            missing = candidate.missingExact().keySet().iterator();
            used = candidate.activeBindings();
            if (used == null && candidate.steps() instanceof PlanStep.Batch batch)
                used = batch.runs() > 0 ? Set.of(batch.recipe()) : Set.of();
            if (used == null) index = new PlanCountComputation(candidate.steps());
        }

        boolean step() {
            if (closed || proved) return true;
            budget.checkpoint();
            do {
                if (index != null) {
                    long next = index.nextIndexBytes();
                    if (!budget.tryReserveSpare(next - held)) return true;
                    held = next;
                    used = index.stepSupport(budget);
                    if (used != null) index = null;
                    continue;
                }
                if (rows == null) {
                    if (used.isEmpty()) return true;
                    rows = used.iterator();
                }
                if (sources != null) {
                    if (sources.hasNext()) {
                        budget.compilationCheck();
                        if (sources.next() != pending) continue;
                        add(pending);
                    }
                    sources = null;
                    pending = null;
                } else if (rows.hasNext()) {
                    budget.operation(PlanningBudget.Operation.SCAN, 1);
                    admit(recipes.get(rows.next()));
                } else if (missing.hasNext()) {
                    budget.operation(PlanningBudget.Operation.SCAN, 1);
                    K key = missing.next();
                    admit(selected.get(key));
                    residual.offer(key);
                } else {
                    // Reopen outputs as well. A co-producer can remove a
                    // conflict between two otherwise cheap producers.
                    if (consumers == null) consumers = used.iterator();
                    if (outputs != null && outputs.hasNext()) {
                        residual.offer(outputs.next());
                    } else if (consumers.hasNext()) {
                        var recipe = recipes.get(consumers.next());
                        outputs = recipe == null ? null : recipe.executionOutputs().keySet().iterator();
                    } else {
                        proposals++;
                        declinedAt = -1;
                        return true;
                    }
                }
            } while (budget.continueTurn());
            return false;
        }

        private void admit(GraphRecipe<K> recipe) {
            if (recipe == null || pool.containsKey(recipe.id()) || excluded.contains(recipe.id())) return;
            if (detached) {
                pending = recipe;
                sources = sourceCompiler.producers(recipe.executionOutputs().keySet().iterator().next()).iterator();
            } else add(recipe);
        }

        @Override public void close() {
            budget.release(held);
            held = 0;
        }
    }

    private boolean add(GraphRecipe<K> recipe) {
        if (recipe == null || pool.containsKey(recipe.id())) return false;
        long bytes = 256L + 96L * (recipe.inputs().size() + (long) recipe.outputs().size());
        if (!budget.tryReserve(bytes)) return false;
        memory += bytes;
        pool.put(recipe.id(), recipe);
        return true;
    }

    /** Keep a started count search intact even as views offer more recipes.
     * New columns belong to the next support, never the leased model. */
    private boolean canExpand() {
        // A full residual pass that added nothing can have deferred choices
        // only because their reservations failed. Revisit on real headroom,
        // not on every worker switch (a declined page may cost no search).
        return residual.pending() && budget.availableBytes() > declinedAt;
    }

    private boolean pending() {
        return !running && owner != null && (incoming != null || owner.latest().revision() != observed);
    }

    boolean ready() {
        if (closed || proved || result != null) return false;
        return pending() || admitted();
    }

    private boolean admitted() {
        return proposals != 0 && !pool.isEmpty() &&
                (running || retrySearch || canExpand() ||
                        pool.size() > searchedSize && pool.size() > 1 && (proposals > 1 || expandedSupport));
    }

    boolean beginTurn() {
        if (running || closed || proved || result != null || !admitted()) return false;
        expanding = canExpand() && !retrySearch;
        if (expanding) residual.begin();
        running = true;
        return true;
    }

    void rejectCandidate() {
        // The local count search already validates its witness. If the outer
        // validator cannot accept it, retain the support pool, not a stale
        // result to emit again. A larger support may start a fresh local turn.
        result = null;
    }

    boolean step() {
        try (var costs = budget.trace(PlanningCostTrace.Origin.SUPPORT_NEIGHBORHOOD, PlanningCostTrace.Stage.SEARCH)) {
            return stepMeasured();
        }
    }

    private boolean stepMeasured() {
        String previousFailure = budget.failureDetail();
        try (var visit = service.enter(budget)) {
            if (pending() && newSupport()) {
                if (incoming.step()) releaseIncoming();
                return false;
            }
            if (!running && !beginTurn()) return true;
            if (expanding) {
                if (!residual.step()) return false;
                expanding = false;
                declinedAt = residual.added() == 0 && residual.pending() ? budget.availableBytes() : -1;
                expandedSupport |= residual.added() > 0;
                budget.note("support_neighborhood", "residual_admission; added=" + residual.added() +
                        "; scanned=" + residual.scanned() + "; recipes=" + pool.size() + "; pending=" + residual.pending());
                // An empty scan is not a new support. Preserve the old cheap
                // path for a single recipe or a single unchanged proposal.
                if (pool.size() < 2 || proposals < 2 && !expandedSupport) { running = false; return true; }
                if (pool.size() == searchedSize) { running = false; return true; }
            }
            if (search == null) {
                retrySearch = false;
                searchedSize = pool.size();
                var recipes = List.copyOf(pool.values());
                for (var recipe : recipes) {
                    budget.operation(PlanningBudget.Operation.SCAN, 1);
                    for (K ignored : recipe.executionOutputs().keySet()) budget.operation(PlanningBudget.Operation.SCAN, 1);
                }
                // This compiler owns its arithmetic cuts and continuations.
                // The scope is frozen for this child even if offers later grow the pool.
                var compiler = new GraphCompiler<>(recipes, sourceCompiler.mode(), sourceCompiler.verificationCatalog());
                exactSearch = owner != null && coversOrder(compiler);
                search = new IntegerCountSearch<>(compiler, target, amount, stock, seeds, external, excluded,
                        preserve, force, budget, started);
                admitting = true;
            }
            if (admitting) {
                if (!search.prepare()) return false;
                admitting = false;
                if (!search.admitted() && residual.releaseRankings() > 0) {
                    releaseSearch();
                    retrySearch = true;
                    budget.note("support_neighborhood", "declined_model_retry_without_rankings; recipes=" + pool.size());
                    return false;
                }
                if (owner != null && search.admitted()) {
                    search.forward(owner, exactSearch ? PlanChannel.Scope.EXACT : PlanChannel.Scope.DELIVERY_ONLY);
                }
                budget.note("support_neighborhood", "start; recipes=" + searchedSize + "; proposals=" + proposals);
            }
            boolean done = search.step();
            if (finishProof()) return true;
            if (!done) return false;
            result = search.result();
            releaseSearch();
            running = false;
            budget.note("support_neighborhood", "handoff; witness=" + (result != null));
            return true;
        } catch (PlanningBudget.Exhausted failure) {
            if (failure.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw failure;
            if (finishProof()) {
                budget.failureDetail(previousFailure);
                return true;
            }
            if (verifiedWitness() != null) {
                finishWitness();
                running = false;
                budget.failureDetail(previousFailure);
                return true;
            }
            releaseSearch();
            retrySearch = residual.releaseRankings() > 0;
            if (retrySearch) {
                // Retry the SAME admitted support before allocating any new
                // ranking window. Its previous work still consumes the request
                // and local quotas, including a handoff at the next step.
                budget.failureDetail(previousFailure);
                budget.note("support_neighborhood", "workspace_retry_without_rankings; recipes=" + pool.size());
                return false;
            }
            running = false;
            budget.failureDetail(previousFailure);
            budget.note("support_neighborhood", "workspace_declined; full_catalog_retained");
            return true;
        }
    }

    long work() { return service.search(); }

    private boolean coversOrder(GraphCompiler<K> local) {
        if (parentScope != PlanChannel.Scope.EXACT || sourceCompiler.mode() != GraphMode.FULL ||
                !excluded.isEmpty() || sourceCompiler.catalog() != sourceCompiler.verificationCatalog()) return false;
        // Both indexes contain only the original recipe objects. A subset
        // with equal producer counts at every reachable key is complete.
        // Check a conservative superset of countClosure's backward edges.
        if (!sameSources(local, target)) return false;
        for (K key : seeds.keySet()) if (!sameSources(local, key)) return false;
        for (var recipe : local.catalog())
            for (K key : recipe.inputs().keySet()) if (!sameSources(local, key)) return false;
        return true;
    }

    private boolean sameSources(GraphCompiler<K> local, K key) {
        budget.compilationCheck();
        return sourceCompiler.producers(key).size() == local.producers(key).size();
    }

    boolean confirmedInfeasible() {
        return proved || exactSearch && search != null && search.confirmedInfeasible();
    }

    private boolean finishProof() {
        if (!confirmedInfeasible()) return false;
        proved = true;
        releaseSearch();
        running = false;
        return true;
    }

    GraphPlan<K> result() {
        return result;
    }

    // The nested count engine returns only replayed positive witnesses.
    GraphPlan<K> verifiedWitness() {
        var plan = search == null ? result : search.confirmedPlan();
        return plan != null && plan.feasible() ? plan : null;
    }

    private void finishWitness() {
        result = verifiedWitness();
        releaseSearch();
    }

    private IntegerCountSearch<K> detachSearch() {
        var previous = search;
        search = null;
        admitting = exactSearch = false;
        return previous;
    }

    private void releaseSearch() {
        var previous = detachSearch();
        if (previous != null) previous.close();
    }

    IntegerCountSearch<K> takeFullSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                                         Map<K, Long> seeds, Set<K> external, Set<String> excluded,
                                         boolean preserve, boolean force, PlanningBudget budget, long started,
                                         OrderProofs<K> proofs) {
        if (closed || proved || expanding || admitting || result != null || search == null ||
                owner != null && (sourceCompiler != compiler || !this.excluded.equals(excluded)) ||
                search.joinFullSearch(compiler, target, amount, stock, seeds, external, excluded,
                        preserve, force, budget, started, proofs) != IntegerCountSearch.Handoff.TRANSFERRED) return null;
        var result = detachSearch();
        close();
        return result;
    }

    long trimRankings(long need) {
        return residual.releaseRankings(need);
    }

    @Override
    public void close() {
        closed = true;
        releaseIncoming();
        releaseSearch();
        residual.close();
        pool.clear();
        budget.release(memory);
        memory = 0;
        running = false;
        retrySearch = false;
    }
}
