// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;

/** An explicit old execution witness is a proposal, never a cached conclusion. */
final class PlanReuseVerification<K> implements AutoCloseable {
    static final String ID = "graph.replay";

    /** Both fixed and captured fresh replays pay one step to set up
     * delivery and one to consume it. Replanning with an owned fold is
     * separate and must not use this lower bound. */
    static long minimumWork(GraphPlan<?> plan, Map<?, Long> required, PlanVerification.DeliveryMinimum delivery) {
        return Funding.minimumWork(plan, required) + delivery.work() + 2;
    }

    /** Validate a retained word and advance the ordinary search on the same
     * service clock. Only the inactive replay can yield space to its owner. */
    static final class Race implements PlanningBudget.Reclaimable {
        private final PlanningBudget budget;
        private final AnytimeQueue queue;
        private final AnytimeQueue.Ticket replay;
        private final Runnable discard;

        Race(PlanningBudget budget, Runnable discard) {
            this.budget = budget;
            this.discard = discard;
            queue = new AnytimeQueue(budget);
            replay = queue.add("replay", ID);
            queue.add("search");
        }

        boolean step(BooleanSupplier verify, BooleanSupplier search) {
            var next = queue.select();
            try (var turn = next.begin()) {
                if (next == replay) return verify.getAsBoolean();
                try (var parked = budget.retained(this)) {
                    return search.getAsBoolean();
                }
            }
        }

        void finish() { queue.finish(); }

        @Override public void trim(long request, PlanningBudget.Pressure level) {
            if (level == PlanningBudget.Pressure.RETIRE) discard.run();
        }
    }

    /** Funding belongs to this order. Even after a static hit, each current
     * inventory lookup and seed obligation is paid validation work. */
    static final class Funding<K> {
        /** An accepted replay must visit every input, required seed and
         * the terminating check below, even before physical verification. */
        static long minimumWork(GraphPlan<?> previous, Map<?, Long> required) {
            return (long) previous.initialExact().size() + required.size() + 1;
        }

        private final GraphPlan<K> previous;
        private final Iterator<Map.Entry<K, BigInteger>> inputs;
        private final Iterator<Map.Entry<K, Long>> seeds;
        private final Iterator<K> retainedSeeds;
        private String rejection;

        Funding(GraphPlan<K> previous, Map<K, Long> required) {
            this.previous = previous;
            inputs = previous.initialExact().entrySet().iterator();
            seeds = required.entrySet().iterator();
            retainedSeeds = previous.seeds().keySet().iterator();
        }

        String rejection() { return rejection; }

        boolean step(Map<K, Long> stock, Set<K> external, PlanningBudget budget) {
            boolean retained = retainedSeeds.hasNext();
            if (retained) budget.cacheScan();
            else budget.charge(1);
            try {
                if (retained) RecipeContract.indexKey(retainedSeeds.next());
                else if (inputs.hasNext()) {
                    var input = inputs.next();
                    var key = RecipeContract.indexKey(input.getKey());
                    if (!external.contains(key) && input.getValue().compareTo(
                            PlanningInventory.exactAmount(stock, key)) > 0) rejection = "stock";
                } else if (seeds.hasNext()) {
                    var seed = seeds.next();
                    if (previous.seeds().getOrDefault(seed.getKey(), 0L) < seed.getValue()) rejection = "required_seeds";
                } else return true;
            } catch (RuntimeException failure) {
                budget.failedLookup("plan_reuse", failure);
                rejection = "stale_input";
            }
            return rejection != null;
        }
    }

    private final GraphPlan<K> proposed;
    private final GraphCompiler<K> compiler;
    private final K target;
    private final long amount;
    private final Map<K, Long> stock, requiredSeeds;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean preserve, forceCraft;
    private final PlanningBudget budget;
    private final long started;
    private final Map<String, GraphRecipe<K>> matched = new LinkedHashMap<>();
    private Funding<K> funding;
    private RecipeContract<K> contract;
    private Iterator<GraphRecipe<K>> selected, producers;
    private String anchor;
    private Map<K, List<GraphRecipe<K>>> physical;
    private PlanVerification<K> verification;
    private PlanVerification.Fold<K> assembled;
    private ForceCraftProof<K> production;
    private SeedStartupGuard<K> startup;
    private long memory;
    private int phase;
    private boolean complete;
    private GraphPlan<K> result;
    private PlanningTelemetry.Observation observation;

    PlanReuseVerification(GraphPlan<K> proposed, GraphCompiler<K> compiler, K target, long amount,
                          Map<K, Long> stock, Set<K> external, Map<K, Long> requiredSeeds,
                          boolean preserve, boolean forceCraft, PlanningBudget budget, long started) {
        this(proposed, compiler, target, amount, stock, external, requiredSeeds, preserve, forceCraft, budget, started, Set.of());
    }

    PlanReuseVerification(GraphPlan<K> proposed, GraphCompiler<K> compiler, K target, long amount,
                          Map<K, Long> stock, Set<K> external, Map<K, Long> requiredSeeds,
                          boolean preserve, boolean forceCraft, PlanningBudget budget, long started, Set<String> excluded) {
        this.excluded = Set.copyOf(excluded);
        this.proposed = proposed;
        this.compiler = compiler;
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.external = external;
        this.requiredSeeds = requiredSeeds;
        this.preserve = preserve;
        this.forceCraft = forceCraft;
        this.budget = budget;
        this.started = started;
    }

    void attachReplan(ReplanProposal<K> suffix) {
        if (phase != 0 || assembled != null || complete) throw new IllegalStateException("Replay already started");
        assembled = suffix.takeFold(proposed, compiler, budget);
    }

    private void releaseFold() {
        if (assembled != null) budget.release(assembled.bytes());
        assembled = null;
    }

    private boolean admit(long bytes) {
        if (assembled != null) {
            if (budget.tryReserveSpare(bytes)) return true;
            releaseFold();
        }
        return budget.tryReserve(bytes);
    }

    // Static binding checks can yield but cannot launch a competing solve.
    boolean expanded() {
        return verification != null && verification.expanded();
    }

    // A missing ID or changed host binding has no physical word to verify.
    // Find the entire set in the current physical catalog before pricing it.
    private boolean lookup() {
        budget.cacheScan();
        try {
            if (phase == 0) {
                if (!proposed.status().executable() || !proposed.missingExact().isEmpty() || proposed.steps() == null ||
                        !RecipeContract.indexKey(proposed.target()).equals(target) || amount != proposed.amount() ||
                        preserve != proposed.preserveSeeds()) return reject("request_semantics");
                long bytes = 512L + 128L * proposed.recipes().size() +
                        192L * (proposed.initialExact().size() + (long) proposed.seeds().size());
                if (!admit(bytes)) return reject("memory_admission");
                memory = bytes;
                if (compiler.catalog() instanceof GraphRecipeCatalog<K> catalog && catalog.producerIndexAvailable()) {
                    physical = catalog.producerIndex();
                    selected = proposed.recipes().values().iterator();
                } else producers = compiler.catalog().iterator();
                phase = 1;
            } else if (matched.size() == proposed.recipes().size() && (selected != null || !producers.hasNext())) {
                selected = matched.values().iterator();
                phase = 2;
            } else if (producers != null && producers.hasNext()) {
                var current = producers.next();
                var previous = proposed.recipes().get(current.id());
                if (previous == null) return false;
                if (excluded.contains(current.id())) return reject("recipe_excluded");
                if (!previous.id().equals(current.id()) || !previous.binding().equals(current.binding()))
                    return reject("recipe_semantics");
                var seen = matched.putIfAbsent(current.id(), current);
                if (seen != null && seen != current) return reject("recipe_semantics");
            } else {
                if (selected == null || anchor != null && !matched.containsKey(anchor) || !selected.hasNext())
                    return reject("recipe_removed");
                var recipe = selected.next();
                if (matched.containsKey(recipe.id())) return false;
                anchor = recipe.id();
                var output = recipe.executionOutputs().keySet().iterator().next();
                producers = physical.getOrDefault(output, List.of()).iterator();
            }
            return false;
        } catch (RuntimeException failure) {
            budget.failedLookup("plan_reuse", failure);
            return reject("stale_binding");
        }
    }

    boolean step() {
        if (complete) { budget.checkCancellation(); return true; }
        if (phase == 0 && observation == null) observation = budget.observeCandidate(PlanningBudget.CandidateOrigin.PLAN_REUSE);
        var observing = observation;
        long work = observing == null ? 0 : budget.threadTicks();
        long nanos = observing == null ? 0 : System.nanoTime();
        try (var costs = budget.trace(PlanningCostTrace.Origin.PLAN_REUSE, PlanningCostTrace.Stage.VERIFY)) {
            budget.phase(PlanningBudget.Phase.VERIFY);
            if (phase < 2) return lookup();
            if (phase == 2) {
                // Check the whole frozen binding before doing any work for
                // this inventory. A reused ID can have different input ports.
                if (contract != null) {
                    var comparison = contract.match(budget);
                    if (comparison == RecipeContract.Result.MORE) return false;
                    if (comparison != RecipeContract.Result.MATCH) return reject("recipe_semantics");
                    contract = null;
                    return false;
                }
                if (selected.hasNext()) {
                    budget.cacheScan();
                    var current = selected.next();
                    var previous = proposed.recipes().get(current.id());
                    if (previous != current) contract = new RecipeContract<>(previous, current);
                    return false;
                }
                if (funding == null) funding = new Funding<>(proposed, requiredSeeds);
                if (!funding.step(stock, external, budget)) return false;
                if (funding.rejection() != null) return reject(funding.rejection());
                phase = 3;
                return false;
            }
            // The child charges its own ports, keys and deductions. Charge
            // the parent only when constructing or consuming a result.
            if (phase > 3) budget.relay();
            else budget.checkpoint();
            switch (phase) {
                case 3 -> {
                    if (assembled == null) verification = PlanVerification.delivery(proposed, budget, forceCraft);
                    else if (forceCraft) verification = assembled.verify(proposed, budget);
                    else verification = PlanVerification.refillFolded(proposed, budget,
                            assembled.word(), assembled.summary());
                    phase = 4;
                }
                case 4 -> {
                    if (!verification.step()) return false;
                    budget.checkpoint();
                    if (forceCraft) {
                        production = new ForceCraftProof<>(proposed, verification, requiredSeeds, budget);
                        if (production.proved()) return checkStartup();
                        phase = 5;
                    } else return checkStartup();
                }
                case 5 -> {
                    if (!production.step()) return false;
                    budget.checkpoint();
                    if (!production.proved()) return reject("force_craft_" + production.outcome());
                    return checkStartup();
                }
                case 6 -> {
                    if (!startup.step()) return false;
                    budget.checkpoint();
                    if (!startup.lost().isEmpty()) return reject("seed_startup");
                    return accept();
                }
                default -> throw new IllegalStateException("Invalid reuse phase");
            }
            return false;
        } catch (IllegalArgumentException invalid) {
            PlanRetention.checkStop(invalid);
            // A supplied witness may be malformed or no longer executable.
            // Reject only this candidate, never learn a stock-dependent failure.
            return reject("invalid_witness");
        } catch (PlanningBudget.Exhausted limit) {
            // Optional verification can release its workspace and leave normal
            // search eligible. Time/work exhaustion and cancellation stay final.
            if (limit.limit() == PlanningStatus.Stop.MEMORY_LIMIT) return reject("memory_limit");
            close();
            throw limit;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        } finally {
            if (observing != null) observing.visit(work, nanos);
        }
    }

    private boolean checkStartup() {
        if (!preserve) return accept();
        // An old PRESERVE flag and an empty seed map are not evidence that
        // the current inventory can restart the plan's consumed cycles.
        startup = new SeedStartupGuard<>(compiler.verificationCatalog(), excluded, verification.summary(), stock, proposed.seeds(),
                external, target, amount, budget);
        phase = 6;
        return false;
    }

    private boolean accept() {
        result = proposed.replayed(verification, budget.nodes(), System.nanoTime() - started);
        budget.note("plan_reuse", "accepted; recipes=" + proposed.recipes().size() +
                "; initial_keys=" + proposed.initialExact().size());
        complete = true;
        if (observation != null) observation.finish(PlanningBudget.CandidateOutcome.ACCEPTED);
        close();
        return true;
    }

    private boolean reject(String reason) {
        budget.note("plan_reuse", "declined; reason=" + reason);
        complete = true;
        if (observation != null) observation.finish(reason.startsWith("memory") ?
                PlanningBudget.CandidateOutcome.INCONCLUSIVE : PlanningBudget.CandidateOutcome.REJECTED);
        close();
        return true;
    }

    GraphPlan<K> result() { return result; }

    @Override
    public void close() {
        if (observation != null) observation.finish(PlanningBudget.CandidateOutcome.ABANDONED);
        if (verification != null) verification.close();
        verification = null;
        if (production != null) production.close();
        production = null;
        if (startup != null) startup.close();
        startup = null;
        releaseFold();
        matched.clear();
        producers = selected = null;
        physical = null;
        funding = null;
        contract = null;
        budget.release(memory);
        memory = 0;
    }
}
