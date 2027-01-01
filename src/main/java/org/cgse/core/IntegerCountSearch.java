// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/** Bounded branch search with retained continuations, shared proofs and verified incumbents. */
final class IntegerCountSearch<K> implements AutoCloseable {

    private CountModelCompilation<K> building;
    private CountOrderModel<K> orderModel;
    private CountSourceMatch<K> sources;
    private RecipeCountModel<K> model;
    private final boolean borrowed;
    private GraphCompiler<K> compiler;
    private CountExecution<K> execution;
    private final K target;
    private final long amount, started;
    private final Map<K, Long> stock, seeds;
    private final Set<K> external;
    private final boolean preserve, force;
    private final boolean compileRecovery;
    private final PlanningBudget budget;
    private final CountTreeFrontier<K> frontier = new CountTreeFrontier<>();
    final CountBounds.Checkpoints checkpoints = new CountBounds.Checkpoints();
    private final CountCutPool materialConflicts;
    private final CountConflictPool choiceConflicts;
    private CountFactReplay replays;
    private boolean sharedFrontier;
    private OrderProofs<K> proofs;
    private OrderProofs<K>.Exchange exchange;
    private boolean joining;
    private CountBranchHistory branchHistory;
    private CountScheduleContinuations<K> scheduleContinuations;
    private final PlanningBudget.Charges preparation = new PlanningBudget.Charges();
    private long compilationWork;
    private final AtomicBoolean stopped = new AtomicBoolean(), released = new AtomicBoolean();
    private volatile PlanningWave running;
    private List<IntegerCountBranch<K>> dispatched = List.of();
    private Incumbent<K> best;
    // One obligation for each admitted ordinary domain, including those
    // currently in a worker. An unfinished or refused domain never pays it.
    private final AtomicLong outstanding = new AtomicLong();
    private final PlanChannel<K> outcomes;
    private volatile Throwable terminalSignal;
    private PlanningBudget.Exhausted terminalLimit;

    PlanningBudget.Exhausted terminalLimit() { return terminalLimit; }
    private volatile boolean unresolved;
    private boolean complete, repairScheduled;
    private boolean portfolioScheduled;
    private boolean rootSplit;
    private CountShellCompilation<K> shell;
    private AnytimeQueue.Ticket shellLane;
    private CountShellCompilation.Proposal shellProposal;
    private boolean shellPrepared;
    private IntegerCountBranch<K> shellProbe;
    private long shellWork;
    private boolean executionBlocked, reachabilityAttempted;
    private boolean executionScoutRequested, executionScoutAssessed;
    private final AnytimeQueue lanes;
    private AnytimeQueue.Ticket tree;
    private AnytimeQueue.Ticket originalState;
    private CountReachability<K> reachability;
    private IntegerCountBranch<K> reachabilityProbe;
    private long reachabilityWork, reachabilityRequest;
    private final CountTreeService service;
    private final PlanningBudget.Charges shellCharges = new PlanningBudget.Charges();
    private final PlanningBudget.Charges reachabilityCharges = new PlanningBudget.Charges();
    private long firstWitnessWork = -1, firstWitnessNanos;
    private int branches, rounds, suspensions, boundPrunes, choicePrunes, peakWidth;
    private long descents, steals;

    private record Incumbent<K>(GraphPlan<K> plan, PlanPreference<K> cost, BigInteger executions, long memory) {}

    IntegerCountSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                       Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean preserve, boolean force,
                       PlanningBudget budget, long started) {
        this(compiler, target, amount, stock, seeds, external, excluded, preserve, force, budget, started, null);
    }

    IntegerCountSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                       Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean preserve, boolean force,
                       PlanningBudget budget, long started, OrderProofs<K> proofs) {
        this(compiler, target, amount, stock, seeds, external, excluded, preserve, force, budget, started, proofs, true);
    }

    IntegerCountSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                       Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean preserve, boolean force,
                       PlanningBudget budget, long started, OrderProofs<K> proofs, boolean compileRecovery) {
        this(compiler, target, amount, stock, seeds, external, excluded, preserve, force, budget, started,
                proofs, compileRecovery, null, null);
    }

    /** Bind a tree to a single fixed stock + purchase scope. Only this
     * factory borrows proposal rows. The closure captures all the
     * same boundary conditions and never registers original-order proofs.
     * This tree runs via step() on the owning worker, with no child wave. */
    static <K> CountProposals<K> bounded(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                                          Map<K, Long> seeds, Set<K> external, Set<String> excluded,
                                          boolean preserve, boolean force, PlanningBudget budget, long started) {
        var paid = PlanningInventory.snapshot(stock);
        var required = PlanningInventory.snapshot(seeds);
        var supplied = Set.copyOf(external);
        var omitted = Set.copyOf(excluded);
        var proposals = new CountProposals<>(compiler, target, amount, paid, supplied, null,
                required, omitted, preserve, force, true, budget, started);
        proposals.addTree(rows -> new IntegerCountSearch<>(compiler, target, amount, paid, required, supplied,
                omitted, preserve, force, budget, started, null, true, rows, null));
        return proposals;
    }

    /** Bind to the graph coordinator's exact order and its model lifetime. */
    static <K> IntegerCountSearch<K> forOrder(CountOrderModel<K> model, boolean preserve, long started) {
        var order = model.order;
        return new IntegerCountSearch<>(model.compiler, order.target(), order.amount(), order.stock(),
                order.required(), order.external(), Set.of(), preserve, order.force(), model.budget, started,
                model.proofs, true, null, model);
    }

    private IntegerCountSearch(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                               Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean preserve, boolean force,
                               PlanningBudget budget, long started, OrderProofs<K> proofs, boolean compileRecovery,
                               RecipeCountModel<K> shared, CountOrderModel<K> orderModel) {
        // Keep cancellation and the order's original wall-clock origin at
        // registration, even when the first service visit comes much later.
        budget.checkpoint();
        this.compileRecovery = compileRecovery;
        this.compiler = compiler;
        this.target = target;
        this.amount = amount;
        this.outcomes = new PlanChannel<>(amount, budget);
        this.stock = PlanningInventory.snapshot(stock);
        // Seed traversal contributes to the closure key. Keep the order
        // supplied by this request and preserve immutable exact amounts.
        this.seeds = shared != null || orderModel != null || seeds instanceof PlanningInventory.FrozenAmounts<?> ?
                seeds : PlanningInventory.orderedCopy(seeds);
        this.external = orderModel != null ? external : PlanningInventory.externalSnapshot(external, target);
        this.preserve = preserve;
        this.force = force;
        this.budget = budget;
        service = new CountTreeService(budget);
        this.proofs = proofs;
        choiceConflicts = new CountConflictPool(budget);
        materialConflicts = new CountCutPool(budget);
        this.started = started;
        borrowed = shared != null || orderModel != null;
        this.orderModel = orderModel;
        model = shared;
        if (!borrowed) building = new CountModelCompilation<>(compiler, target, amount, this.stock, this.seeds,
                this.external, Set.copyOf(excluded), force, false, budget);
        lanes = new AnytimeQueue(budget);
    }

    /** Registering a frontier does not run it. The first and all resumed
     * preparation visits use the same outer service and order ledgers.
     * Only the completed model can receive proofs or own a branch. */
    boolean prepare() {
        if (tree != null || complete || stopped.get()) return true;
        try (var costs = budget.trace(budget.traceContext() == null ? PlanningCostTrace.Origin.INTEGER_COUNTS : null,
                PlanningCostTrace.Stage.PREPARE)) {
            boolean compiling = orderModel != null || building != null;
            if (orderModel != null) {
                if (!orderModel.step()) return false;
                model = orderModel.model();
                compilationWork = orderModel.work();
                orderModel = null;
            } else if (building != null) {
                long start = budget.threadTicks();
                try {
                    if (!building.step()) return false;
                    model = building.take();
                    building.close();
                    building = null;
                } finally {
                    compilationWork += preparation.add(budget, start);
                }
            }
            if (model == null) {
                complete = true;
                close();
                return true;
            }
            if (compiling && budget.yieldRequested()) return false;
            if (proofs != null) {
                if (exchange == null) exchange = proofs.connect(model, choiceConflicts);
                if (!exchange.ready()) return false;
            }
            // Start with one pass over the coordinates. Subsequent service
            // follows measured visits, including every donated partition.
            tree = lanes.add("tree", "count_tree",
                    ((long) model.keys.size() + model.recipes.size()) * PlanningBudget.WORK_SCALE, 0);
            execution = CountExecution.deferred(model, budget);
            if (exchange != null) {
                if (acceptRootProof()) return true;
                exchange.receive();
            }
            branchHistory = new CountBranchHistory(model.recipes.size(), budget);
            scheduleContinuations = new CountScheduleContinuations<>(model, budget);
            if (!reuseCountFacts()) {
                enqueue(List.of());
                retainReplays();
            }
            return true;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    // Sessions recheck support against this exact model. An empty
    // conjunction closes the model without admission to a bounded pool,
    // branch construction or another search turn.
    private boolean reuseCountFacts() {
        closeReplays();
        var checked = compiler.countSessions.reuse(model, budget, replay -> {
            if (budget.algorithmEnabled(CountFactReplay.SESSION)) replayOwner().session(replay);
        });
        for (var conflict : checked) if (conflict.assumptions().isEmpty()) {
            outcomes.proveOriginal();
            return true;
        }
        choiceConflicts.transfer(checked);
        // CountBounds already divides every original material row by the
        // gcd of its coefficients, rounding the bound down. A positive
        // multiple of a single premise has the same primitive inequality.
        // Keep the proof receipt but do not teach it to the branch twice.
        var cuts = compiler.rowTemplates.reuse(model, budget, replay -> {
            if (!replay.singleParent() && budget.algorithmEnabled(CountFactReplay.MATERIAL))
                replayOwner().material(replay);
        });
        for (var cut : cuts) if (!cut.singleParent()) materialConflicts.offer(cut);
        return false;
    }

    private CountFactReplay replayOwner() {
        if (replays == null) replays = new CountFactReplay(budget);
        return replays;
    }

    private void retainReplays() {
        if (replays != null && !replays.retain()) closeReplays();
    }

    private void closeReplays() {
        if (replays != null) replays.close();
        replays = null;
    }

    private boolean acceptRootProof() {
        if (exchange == null || !exchange.closesModel()) return false;
        outcomes.proveOriginal();
        return true;
    }

    boolean step() {
        return step(null);
    }

    boolean sharesOrderProofs(OrderProofs<K> other) { return proofs != null && proofs == other; }

    // A branched tree owns its own parallel frontier. Until then its
    // single continuation may run alongside independent graph cursors.
    boolean singleLane() { return running == null && frontier.size() <= 1; }

    boolean admitted() { return tree != null && model != null; }

    enum Handoff { PENDING, DECLINED, SHARED, TRANSFERRED }

    /** A support owner can prepare this during its normal visits. The
     * destination still checks the exact request before taking ownership. */
    boolean prepareTransfer(GraphCompiler<K> destination, Set<String> excluded) {
        if (borrowed || !admitted()) return true;
        if (sources == null || !sources.applies(destination, excluded)) {
            releaseSources();
            sources = new CountSourceMatch<>(model, compiler, destination, excluded, preserve, budget);
        }
        if (!sources.step()) return false;
        if (sources.refused()) releaseSources();
        return true;
    }

    boolean coversSources() { return sources != null && sources.accepted(); }

    private void releaseSources() {
        if (sources != null) sources.close();
        sources = null;
    }

    /** Join an idle scout to its own order; preserve differently ordered searches. */
    Handoff joinFullSearch(GraphCompiler<K> destination, K target, long amount, Map<K, Long> stock,
                    Map<K, Long> seeds, Set<K> external, Set<String> excluded, boolean preserve, boolean force,
                    PlanningBudget budget, long started, OrderProofs<K> proofs) {
        if (complete || stopped.get() || running != null || !dispatched.isEmpty() ||
                this.proofs != null || proofs == null || !compileRecovery || this.budget != budget || this.started != started)
            return Handoff.DECLINED;
        if (!admitted() || borrowed) return Handoff.DECLINED;
        budget.checkpoint();
        if (!this.target.equals(target) || this.amount != amount || this.preserve != preserve || this.force != force ||
                model.graphMode != destination.mode()) return Handoff.DECLINED;
        if (!prepareTransfer(destination, excluded)) return Handoff.PENDING;
        if (!coversSources()) return Handoff.DECLINED;
        var agreement = sources.request(target, this.stock, this.seeds, this.external, stock, seeds, external);
        if (agreement == CountSourceMatch.Agreement.PENDING) return Handoff.PENDING;
        releaseSources();
        if (agreement == CountSourceMatch.Agreement.DECLINED) return Handoff.DECLINED;
        boolean sameOrder = agreement == CountSourceMatch.Agreement.EXACT;
        // Keep this model's columns, branches, cuts and execution continuations
        // together. No live state is remapped into a different recipe order.
        this.compiler = destination;
        this.proofs = proofs;
        exchange = proofs.connect(model, choiceConflicts);
        // This search has already passed the destination's own scope check.
        // A third model may own the order clauses. Its comparison belongs
        // to the adopted search, never to another attempt at taking it.
        joining = !finishHandoff();
        if (partitionComplete()) return Handoff.TRANSFERRED;
        if (!sameOrder) {
            // Recipe order diversifies actual branching and candidate search.
            // A complete supply match permits clauses, not removal of that arm.
            budget.note("integer_counts_share", "complete_scope; distinct_order; recipes=" + model.recipes.size());
            return Handoff.SHARED;
        }
        budget.note("integer_counts_transfer", "complete_scope; recipes=" + model.recipes.size() +
                "; retained_work=" + service.work() + "; branches=" + branches);
        return Handoff.TRANSFERRED;
    }

    private boolean finishHandoff() {
        if (!exchange.ready()) return false;
        if (acceptRootProof()) return true;
        exchange.publish();
        if (reuseCountFacts()) return true;
        retainReplays();
        model.recoveryTemplates = compiler.recoveryTemplates;
        model.rowTemplates = compiler.rowTemplates;
        exchange.receive();
        return true;
    }

    /** Pull original order clauses into an optional program view. No reverse inference is made. */
    void importProgramConflicts(RecipeCountModel<K> original, Map<String, PlanStep> programs, List<CountConflict> conflicts) {
        if (!admitted() || partitionComplete() || conflicts.isEmpty() || service.work() != 0) return;
        Map<String, Integer> positions = new HashMap<>();
        for (int i = 0; i < original.recipes.size(); i++) positions.put(original.recipes.get(i).id(), i);
        List<Map<Integer, BigInteger>> terms = new ArrayList<>();
        for (int i = 0; i < original.recipes.size(); i++) terms.add(new LinkedHashMap<>());
        for (int i = 0; i < model.recipes.size(); i++) {
            String id = model.recipes.get(i).id();
            Map<String, BigInteger> counts = programs.containsKey(id) ? PlanCountComputation.of(programs.get(id)) : Map.of(id, BigInteger.ONE);
            for (var entry : counts.entrySet()) {
                budget.charge(1);
                Integer position = positions.get(entry.getKey());
                if (position == null) throw new IllegalArgumentException("Unmapped program recipe " + entry.getKey());
                terms.get(position).put(i, entry.getValue());
            }
        }
        CountMapping mapping = new CountMapping(terms.stream().map(row -> new CountMapping.Expression(row, BigInteger.ZERO)).toList());
        choiceConflicts.add(mapping.conflicts(conflicts, budget));
        budget.note("count_program_conflicts", "pulled=" + conflicts.size() + "; scope=optional_program_view");
    }

    boolean step(PlanningScheduler.Slice slice) {
        try (var shared = proofs == null ? null : budget.retained(proofs);
             var feedback = budget.retained(choiceConflicts);
             var cuts = budget.retained(materialConflicts);
             var retained = budget.retained(checkpoints);
             var costs = budget.trace(budget.traceContext() == null ? PlanningCostTrace.Origin.INTEGER_COUNTS : null, PlanningCostTrace.Stage.SEARCH)) {
            if (tree == null || joining) {
                if (joining) {
                    if (complete || stopped.get()) return true;
                    if (!finishHandoff()) return false;
                    joining = false;
                } else if (!prepare()) return false;
                if (complete || stopped.get()) return true;
                if (!partitionComplete() && budget.yieldRequested()) return false;
            }
            try (var pending = replays == null ? null : budget.retained(replays)) {
                return stepMeasured(slice);
            }
        } catch (Error failure) {
            recordSignal(failure);
            throw failure;
        } catch (RuntimeException failure) {
            // A caller can consume the search directly without a parent
            // limited() hook. Only completed work can authorize recovery.
            recordSignal(failure);
            PlanRetention.checkSignal(failure);
            budget.checkCancellation();
            if (PlanningWave.inFlight(running)) throw failure;
            collectCompleted();
            if (!settled()) throw failure;
            terminalLimit = PlanRetention.exhaustion(failure);
            if (terminalLimit == null) PlanRetention.secondaryFailure(budget, "count_refinement", failure);
            complete = true;
            close();
            return true;
        }
    }

    private boolean stepMeasured(PlanningScheduler.Slice slice) {
        if (complete) return true;
        var returning = running;
        if (returning != null) {
            if (!returning.isDone()) return false;
            harvest(true);
        }
        if (partitionComplete()) return finish(true);
        if (exchange != null && best == null) {
            long before = budget.threadTicks();
            try {
                // A visit can resume on another worker or after another full-model
                // frontier. Exchange only new revisions while the workers are idle.
                if (!exchange.ready()) return false;
                if (acceptRootProof()) return finish(true);
                exchange.receive();
                exchange.publish();
            } finally {
                service.account(before);
            }
        }
        // A verified plan is already visible. Finish its peers that are
        // assembling or checking an execution word, without opening another
        // speculative tree or assigning a fixed improvement allowance.
        if (best != null) {
            frontier.keepReplays();
            if (frontier.isEmpty()) return finish(false);
        }
        // The return path settles a previously won turn. Finish any
        // conclusive result above, but do not bypass the parent queue
        // to start another search or fork a second wave.
        if (returning != null) return false;
        budget.requireSearchRoom();
        budget.relay();
        if (best == null && executionScoutRequested && !executionScoutAssessed && !reachabilityAttempted && rounds != 0) {
            executionScoutAssessed = true;
            long before = budget.threadTicks();
            boolean smallPopulation;
            try { smallPopulation = compileRecovery && CountReachability.smallClosedPopulation(model); }
            finally { service.account(before); }
            if (smallPopulation) {
                prepareReachability();
                // Optional admission failure must not suppress the older
                // recovery attempt after an actual execution conflict.
                if (reachability == null) reachabilityAttempted = false;
            }
        }
        if (best == null && !reachabilityAttempted &&
                (executionBlocked || unresolved && frontier.isEmpty())) prepareReachability();
        if (best != null && shellLane != null) closeShell();
        if (best != null && reachability != null) closeReachability();
        // A new proof can guide a child or another root search. It cannot
        // change the premises of an already running arithmetic pass.
        if (replays != null) {
            if (best != null || frontier.isEmpty() || replays.empty()) closeReplays();
            else if (sharedFrontier) replays.activate(lanes);
        }
        // A different lane can win the visit and consume the freed space.
        // Recheck the request until the owner actually resumes.
        if (reachabilityRequest != 0)
            originalState.ready(budget.availableBytes() >= reachabilityRequest);
        var lane = lanes.select();
        if (lane == null) return finish(reachabilityRequest == 0 && !unresolved && best == null);
        try (var turn = lane.begin()) {
            if (replays != null && replays.owns(lane)) {
                long before = budget.threadTicks();
                boolean closed;
                try {
                    closed = replays.step(lane, choiceConflicts, materialConflicts);
                } finally {
                    service.account(before);
                }
                if (closed) {
                    outcomes.proveOriginal();
                    return finish(true);
                }
                return false;
            }
            if (lane == shellLane) {
                do {
                    long before = budget.turnTicks();
                    budget.checkpoint();
                    if (stepShell()) return true;
                    if (before == budget.turnTicks()) break;
                } while (shellLane != null && !turn.yielded());
                return false;
            }
            if (lane == originalState) {
                reachabilityRequest = 0;
                do {
                    long before = budget.turnTicks();
                    budget.checkpoint();
                    if (stepReachability()) return true;
                    if (reachabilityRequest != 0 || before == budget.turnTicks()) break;
                } while (reachability != null && !turn.yielded());
                return false;
            }
            // Sharing the root bounds unlocks all pending views. Retire this
            // preference once there are alternatives or a real partition.
            // A whole search tree cannot inherit the privilege of that pass.
            var root = frontier.single();
            if (root != null && root.ownsPartition && root.current.isEmpty() && root.propagating != null)
                turn.focus();
            return stepTree(slice);
        }
    }

    private boolean stepTree(PlanningScheduler.Slice slice) {
        long setup = budget.threadTicks();
        try {
            prepareDispatch(slice == null ? 1 : slice.searchWidth());
        } finally {
            service.account(setup);
        }
        if (frontier.isEmpty()) {
            tree.finish();
            return shellLane == null && reachability == null && finish(!unresolved && best == null);
        }
        // One initial continuation per worker. Pre-claiming a second wave
        // forces it to run even after that worker has yielded. Extra work is
        // acquired by TreeTurn.transfer while the same visit still has room.
        // Publishing new cuts can consume the remaining visit. Snapshot
        // them while every branch is still queued, before sizing the wave.
        var guidance = new Guidance();
        return dispatchWave(frontier.take(slice, budget, service), slice, guidance);
    }

    /** Transfer exclusive ownership of a mutable wave before the first
     * interruptible snapshot. Only its coordinator may start or harvest it. */
    boolean dispatchWave(List<IntegerCountBranch<K>> wave, PlanningScheduler.Slice slice) {
        return dispatchWave(wave, slice, null);
    }

    private boolean dispatchWave(List<IntegerCountBranch<K>> wave, PlanningScheduler.Slice slice, Guidance guidance) {
        if (running != null || !dispatched.isEmpty() || complete || stopped.get())
            throw new IllegalStateException("Count search cannot accept another wave");
        dispatched = wave;
        if (wave.isEmpty()) return finish(false);
        peakWidth = Math.max(peakWidth, wave.size());
        rounds++;
        if (guidance == null) guidance = new Guidance();
        if (slice != null && wave.size() > 1) {
            synchronized (this) {
                if (stopped.get()) throw new IllegalStateException("Closed count search");
                running = new TreeTurn(slice, wave, guidance).start();
            }
            return false;
        }
        for (var branch : wave) guidance.visit(branch);
        merge(wave, true);
        dispatched = List.of();
        return false;
    }

    /** Immutable for the duration of a visit. Only an independently
     * validated and priced solution supplies an improvement bound. */
    private final class Guidance {
        final List<ExactLinearProgram.Constraint> materials = materialConflicts.snapshot();
        final List<CountGuard> support = materialConflicts.guards();
        final List<CountConflict> choices = choiceConflicts.snapshot();
        final PlanPreference<K> incumbent = best == null ? null : best.cost();
        // Replaying an already admitted word must not materialize a
        // catalog-wide vector or run an interruptible count pass. Only an
        // actual neighborhood may read the known, sparse original counts.
        final Map<String, BigInteger> counts = best == null ? null : best.plan().knownPatternTimes();

        void visit(IntegerCountBranch<K> branch) { visit(branch, stopped::get); }

        void visit(IntegerCountBranch<K> branch, java.util.function.BooleanSupplier pause) {
            if (!sameOrder(branch)) return;
            branch.publisher = IntegerCountSearch.this;
            branch.incumbentCounts = counts;
            try {
                branch.run(materials, support, choices, incumbent,
                        branch.role.proofOnly() ? CountPortfolioPolicy.Mode.PROOF :
                        incumbent == null ? CountPortfolioPolicy.Mode.FIRST_WITNESS : CountPortfolioPolicy.Mode.IMPROVEMENT,
                        pause);
            } finally {
                branch.incumbentCounts = null;
            }
        }
    }

    /**
     * One bounded visit per worker. A lane finishing early can descend
     * into a fresh child or steal an untouched sibling without a new fork.
     * Only frontier transfers run under this lock. The normal merge path
     * registers all children before paying the parent's proof obligation.
     * The scheduler's private drain still owns every unfinished branch.
     */
    private final class TreeTurn {
        final PlanningScheduler.Slice slice;
        final List<IntegerCountBranch<K>> live;
        volatile Guidance guidance;
        final PlanningWave.Exchange exchange = new PlanningWave.Exchange(outcomes);

        TreeTurn(PlanningScheduler.Slice slice, List<IntegerCountBranch<K>> wave, Guidance guidance) {
            this.slice = slice;
            this.live = wave;
            this.guidance = guidance;
        }

        PlanningWave start() {
            var tasks = new ArrayList<Supplier<Boolean>>(live.size());
            for (var branch : live) tasks.add(() -> service(branch));
            // The tracked barrier itself owns the mutable visit list. An
            // untracked projection can still be pending when dispose runs.
            return new PlanningWave(slice, PlanningBudget.Phase.SOLVE, tasks);
        }

        private Boolean service(IntegerCountBranch<K> branch) {
            try (var retained = budget.retained(checkpoints)) {
                while (true) {
                    var observed = guidance;
                    // The frontier keeps active physical replays after a first
                    // witness. Do not preempt that same work here and force
                    // an extra visit just to finish a promised comparison.
                    // Cancellation and the original grant still apply.
                    var current = branch;
                    observed.visit(current, () -> stopped.get() ||
                            current.replay == null && (exchange.changed() || observed != guidance));
                    if (exchange.changed()) return true;
                    // A sibling merged new conflicts while this branch was
                    // running. Import only a complete immutable snapshot at
                    // a cursor boundary, still inside this worker's visit.
                    if (observed != guidance && branch.plan == null && branch.children.isEmpty() &&
                            branch.state == IntegerCountBranch.State.OPEN && slice.tryDispatchWorker()) continue;
                    // Completed witnesses are already visible to the anytime
                    // publisher. Keep their comparison in frontier order so
                    // completion races do not break ties on incomparable costs.
                    if (branch.plan != null ||
                            branch.state == IntegerCountBranch.State.OPEN && branch.children.isEmpty()) return true;
                    branch = transfer(branch);
                    if (branch == null) return true;
                }
            } catch (RuntimeException | Error failure) {
                recordSignal(failure);
                throw failure;
            }
        }

        private synchronized IntegerCountBranch<K> transfer(IntegerCountBranch<K> branch) {
            if (terminalSignal != null || stopped.get() || budget.workRejected()) return null;
            boolean children = !branch.children.isEmpty() && branch.ownsPartition;
            boolean changed = !branch.learnedChoices.isEmpty() || !branch.learnedMaterials.isEmpty() ||
                    !branch.supportConflicts.isEmpty();
            merge(List.of(branch), true);
            live.remove(branch);
            if (changed && !partitionComplete()) guidance = new Guidance();
            if (branch.state == IntegerCountBranch.State.OPEN || frontier.isEmpty() ||
                    partitionComplete() || best != null) return null;

            var next = frontier.transfer(slice, budget, children);
            if (next == null) return null;
            live.add(next);
            if (children) descents++;
            else steals++;
            return next;
        }
    }

    PlanningWave pendingWave() { return running; }

    CompletableFuture<?> waitingFor() {
        return PlanningWave.observe(running);
    }

    boolean awaitingWorkers() {
        return PlanningWave.inFlight(running);
    }

    void considerExecutionScout() { executionScoutRequested = true; }

    private void harvest(boolean continueSearch) {
        var future = running;
        running = null;
        long before = budget.turnTicks();
        try {
            // The drain has stopped every child. Recover independently
            // verified siblings even if another worker hit a limit.
            merge(dispatched, continueSearch && !future.isCompletedExceptionally());
            future.join();
        } catch (RuntimeException | Error failure) {
            // Both merge paths have already inspected settled siblings.
            // Repeating a failed comparison here can also prevent cleanup.
            dispatched.forEach(IntegerCountBranch::close);
            Throwable cause = PlanRetention.cause(failure);
            if (cause instanceof PlanningBudget.Exhausted limit) throw limit;
            throw failure;
        } finally {
            dispatched = List.of();
            // Asynchronous harvest is outside the tree lease. The workers
            // have already returned their own ticks via delegation.
            tree.account(budget.turnTicks() - before);
        }
    }

    private boolean sameOrder(IntegerCountBranch<K> branch) {
        if (branch.model != model || branch.budget != budget) return false;
        // Registered children inherit the exact admission scope. A separate
        // probe must match it before being attached or sharing feedback.
        if (branch.publisher != null) return branch.publisher == this;
        return branch.amount == amount && branch.force == force && branch.preserve == preserve &&
                Objects.equals(branch.target, target) && PlanningInventory.sameAmounts(branch.seeds, seeds) &&
                branch.external.equals(external) && PlanningInventory.sameAmounts(branch.stock, stock);
    }

    // Called by the owning worker only after original-domain physical
    // validation. Do not transfer workspace or compare partially priced plans.
    void publishWitness(IntegerCountBranch<K> branch) {
        if (branch.model == model && branch.publisher == this && branch.state == IntegerCountBranch.State.FOUND &&
                branch.plan != null && branch.plan.status().executable() && branch.plan.missingExact().isEmpty())
            outcomes.witness(branch.plan, true);
    }

    void publishContradiction(IntegerCountBranch<K> branch) {
        if (branch.model != model || branch.publisher != this || (!branch.assumptionsClosed && !branch.cursorClosed)) return;
        if (branch.proofContradiction) outcomes.proveOriginal();
        if (branch.children.isEmpty() && (branch.owesCoverage() || branch.cursorClosed)) closePartition(branch);
    }

    // Only the live arithmetic producer can name the premises that
    // established its exclusion. The shared pool also holds physical
    // execution failures and cannot supply a portable proof.
    void retainBound(IntegerCountBranch<K> branch, CountBounds.Evidence evidence) {
        if (branch.model == model && branch.publisher == this)
            budget.prepareCache("count_session", () -> compiler.countSessions.remember(model, evidence, budget));
    }

    // Single writer per branch. A parent is released only after all its
    // children are registered. No queue walks or harvests on the read side.
    private void closePartition(IntegerCountBranch<K> branch) {
        if (branch.model != model || branch.publisher != this || !branch.ownsPartition) return;
        branch.ownsPartition = false;
        if (outstanding.decrementAndGet() == 0 && !unresolved && !settled()) {
            outcomes.proveOriginal();
            budget.note("count_proof_task", "scope=closed_partition; outcome=PROVEN_INFEASIBLE");
        }
    }

    boolean partitionComplete() { return outcomes.latest().status().originalInfeasible(); }

    void forward(PlanChannel<K> owner, PlanChannel.Scope scope) {
        outcomes.forward(owner, scope);
    }

    /** Coordinator only, after every member of the supplied wave has stopped. */
    void collectSettled(List<IntegerCountBranch<K>> wave) {
        // Inspect every completed sibling before optional conflict caches or
        // resumed workspaces can encounter the shared limit. An earlier sibling
        // exhausting during merge must not hide a later closed root proof.
        for (var branch : wave) if (branch.proofContradiction &&
                branch.state == IntegerCountBranch.State.DEAD && sameOrder(branch)) {
            outcomes.proveOriginal();
            budget.note("count_proof_task", "scope=full_root; outcome=PROVEN_INFEASIBLE; work=" + branch.auxiliaryWork);
        }
        for (var branch : wave) if (branch.state == IntegerCountBranch.State.FOUND) retain(branch);
    }

    private void merge(List<IntegerCountBranch<K>> wave, boolean continueSearch) {
        // Commit every paid conclusion before feedback, child setup or
        // another sibling can hit the request limit.
        for (var branch : wave) {
            service.collect(branch);
            if (branch.choicePruned) choicePrunes++;
        }
        // All worker debits above come from branch-owned receipts,
        // including the inline worker. Only now start a coordinator visit:
        // conflict implications, child propagation and repair setup also
        // belong to this scout. Never start its clock before inline run().
        long before = budget.threadTicks();
        try {
            collectSettled(wave);
            // Workers leave local stops to their owner. A refused
            // cumulative debit, however, closes every search on this account.
            // Commit the whole wave first, but do not start feedback, another
            // view, or a parent recovery on the already refused account.
            if (continueSearch && budget.workRejected()) {
                budget.checkCancellation();
                throw new PlanningBudget.Exhausted(PlanningStatus.Stop.SEARCH_LIMIT);
            }
            consumeBranches(wave, continueSearch);
        } finally {
            service.account(before);
        }
    }

    private void consumeBranches(List<IntegerCountBranch<K>> wave, boolean continueSearch) {
        for (var branch : wave) {
            if (!continueSearch || !sameOrder(branch)) {
                if (branch.ownsPartition && branch.state != IntegerCountBranch.State.FOUND) unresolved = true;
                branch.close();
                continue;
            }
            // collectSettled already retained every priced sibling. Once
            // a delivery exists, this search only drains in-flight physical
            // replays (the same policy as stepMeasured). Do not pay to build
            // children, scouts or fresh vector replays which cannot run.
            if (best != null) {
                if (branch.state == IntegerCountBranch.State.OPEN && branch.replay != null)
                    suspend(branch);
                else branch.close();
                continue;
            }
            // A root already validating a candidate does not need a duplicate
            // count model. Offer the structural projection once the ordinary
            // root starts solving or needs a different physical order.
            if (compileRecovery && budget.algorithmEnabled("count_suffix") && !shellPrepared && branch.ownsPartition &&
                    branch.current.isEmpty() && branch.state == IntegerCountBranch.State.OPEN &&
                    !branch.partitioned && !branch.pendingSchedule() && branch.replay == null &&
                    branch.lower != null && branch.upper != null) {
                shellPrepared = true;
                shellLane = lanes.add("suffix", "count_suffix", (model.incidences + model.recipes.size()) * PlanningBudget.WORK_SCALE, 0);
            }
            // A stalled speculative ordering may send a local neighborhood
            // into a long repair without ever closing a physical branch.
            // Invite an independent small-state scout, not a contradiction.
            executionScoutRequested |= branch.failureNeighborhood != null;
            executionBlocked |= branch.needsRepair || branch.executionRefined;
            if (branch.needsRepair && !repairScheduled) enqueueRepair();
            try {
                shareFeedback(branch);
            } catch (PlanningBudget.Exhausted limit) {
                throw limit;
            } catch (RuntimeException fault) {
                // A completed sibling already settled the original question.
                // Keep the witness/proof; only the shared cache may be partial.
                if (!settled()) throw fault;
                PlanRetention.secondaryFailure(budget, "count_feedback", fault);
            }
            // This is a publication outbox, like learnedMaterials above.
            // Replaying an oversized batch on every yield makes its evicted
            // entries evict one another again, without new proof or usage.
            // Optional cache refusal/eviction loses pruning, never coverage.
            branch.usedMaterials.clear();
            branch.supportConflicts.clear();
            branch.usedSupport = null;
            branch.learnedMaterials.clear();
            // A proof scout may discover a useful count vector whose execution
            // requires support branching. Keep the primary search responsible
            // for those domains; otherwise a bounded optional task could spawn
            // an unbounded ordinary frontier outside its own allowance.
            boolean handedOff = !branch.children.isEmpty() && !branch.role.proofOnly();
            if (handedOff && branch.ownsPartition && branch.current.isEmpty() &&
                    branch.state == IntegerCountBranch.State.SPLIT) {
                // Only start independent root variants for a genuine optimization split.
                // Physical partitions and single-variable splits have no distinct orderings.
                if (branch.modelViews != null) {
                    var reduced = branch.modelViews.reduced();
                    var view = reduced == null ? branch.modelViews.original() : reduced;
                    rootSplit = view.shape().unfixed() > 1;
                }
            }
            if (handedOff) for (var child : branch.children) enqueue(child, branch);
            branch.clearChildren();
            if (handedOff && (branch.state == IntegerCountBranch.State.SPLIT || branch.cursorClosed))
                closePartition(branch);
            if (duplicateAuxiliary(branch)) {
                budget.note("count_portfolio_reuse", "identical_rows_domains_and_recipe_mapping; retired_mode=" + branch.role.id);
                branch.close();
                continue;
            }
            switch (branch.state) {
                case OPEN -> suspend(branch);
                case FOUND -> branch.close();
                case SPLIT -> {
                    // Keep owned root searches across the split. Children keep
                    // complete coverage; local cutoffs of this optional parent
                    // neither remove children nor open another domain.
                    if (branch.retainSplitWitness()) {
                        branch.deferredVisit = true;
                        suspend(branch);
                    } else branch.close();
                }
                case UNRESOLVED -> {
                    var next = resumeUnresolved(branch);
                    if (next != null) {
                        next.deferredVisit = true;
                        suspend(next);
                    }
                }
                case PRUNED -> {
                    boundPrunes++;
                    branch.close();
                }
                default -> branch.close();
            }
        }
    }

    private void suspend(IntegerCountBranch<K> branch) {
        suspensions++;
        // A resumed parent remains a continuation across worker grants.
        frontier.add(branch);
    }

    // Consume a stopped worker. Resumable cursors keep their coverage.
    // A stranded vector gets only the original physical context: inherited
    // bounds, conflicts, lower cost and child partitions belong to the
    // retired search, even when replay is successful.
    IntegerCountBranch<K> resumeUnresolved(IntegerCountBranch<K> branch) {
        if (branch.state != IntegerCountBranch.State.UNRESOLVED || !sameOrder(branch))
            throw new IllegalStateException("Not an unresolved branch of this order");
        if (branch.resumeSearch()) return branch;
        if (branch.ownsPartition && branch.owesCoverage()) unresolved = true;
        var vector = branch.remainingVector();
        branch.close();
        if (vector == null) return null;
        var next = proposalOwner();
        try {
            next.vectorCandidate(vector);
            if (next.state == IntegerCountBranch.State.OPEN) return next;
        } catch (RuntimeException | Error failure) {
            next.close();
            throw failure;
        }
        next.close();
        return null;
    }

    private void shareMaterial(ExactLinearProgram.Constraint row) {
        if (materialConflicts.offer(row))
            choiceConflicts.add(List.of(new CountConflict(List.of(CountConflict.opposite(row)))));
    }

    private void shareFeedback(IntegerCountBranch<K> branch) {
        for (var row : branch.learnedMaterials) shareMaterial(row);
        for (var condition : branch.supportConflicts) materialConflicts.offer(condition);
        materialConflicts.used(branch.usedMaterials, branch.usedSupport);
        branch.publishChoices(choiceConflicts);
    }

    private boolean duplicateAuxiliary(IntegerCountBranch<K> branch) {
        if (!branch.role.lcg() || !branch.auxiliaryLive || branch.auxiliaryCompared ||
                branch.state != IntegerCountBranch.State.OPEN && branch.state != IntegerCountBranch.State.UNRESOLVED)
            return false;
        branch.auxiliaryCompared = true;
        return frontier.duplicates(branch);
    }

    private void prepareDispatch(int workers) {
        if (best != null) return;
        if (scheduleContinuations.hasPending()) {
            int slots = frontier.scheduleOpenings(workers, budget);
            while (slots-- > 0 && scheduleContinuations.hasPending() && enqueueSchedule()) {}
        }
        if (!portfolioScheduled && (rootSplit || unresolved && frontier.isEmpty())) enqueuePortfolio();
    }

    private boolean enqueueSchedule() {
        IntegerCountBranch<K> branch = null;
        try {
            budget.dispatch();
            branch = proposalOwner();
            if (branch.state != IntegerCountBranch.State.OPEN) return false;
            var schedule = scheduleContinuations.takePending();
            if (schedule == null) return false;
            branch.scheduledCandidate(schedule);
            frontier.add(branch);
            branch = null;
            branches++;
            return true;
        } finally {
            if (branch != null) branch.close();
        }
    }

    /** Lift a program expressed in this order's original coordinates.
     * The producer owns the returned branch until handoff or cleanup. It can
     * deliver a physically checked plan but cannot close the search domain. */
    IntegerCountBranch<K> proposal(BigInteger[] counts, PlanStep word) {
        Objects.requireNonNull(word);
        if (stopped.get() || !prepare() || !admitted()) throw new IllegalStateException("Inactive count search");
        if (counts.length != model.recipes.size()) throw new IllegalArgumentException("Wrong count dimension");
        var branch = proposalOwner();
        try {
            branch.compiledCandidate(counts, word);
            return branch;
        } catch (RuntimeException | Error failure) {
            branch.close();
            throw failure;
        }
    }

    private IntegerCountBranch<K> proposalOwner() {
        var branch = new IntegerCountBranch<>(model, execution, target, amount, stock, seeds, external,
                preserve, force, budget, started, List.of(), scheduleContinuations);
        branch.publisher = this;
        return branch;
    }

    private void retain(IntegerCountBranch<K> branch) {
        if (!sameOrder(branch) || branch.plan == null || !branch.plan.status().executable() || !branch.plan.missingExact().isEmpty()) return;
        if (branch.workspace() == 0) return; // Already transferred or disposed.
        // Strict preference is transitive, including a strict win on
        // a known prefix. A previous nonwinner cannot dominate a later
        // improvement. Only the incumbent needs a live workspace.
        if (best != null) {
            try {
                boolean better = best.cost() != null && branch.preference != null
                        ? branch.preference.preferredTo(best.cost())
                        : PlanPreference.preferredPrefix(branch.plan, branch.witnessExecutions,
                                best.plan(), best.executions());
                if (!better) return;
            } catch (RuntimeException failure) {
                PlanRetention.secondaryFailure(budget, "count_comparison", failure);
                return;
            }
        }
        // Transfer only the paid program storage. Harvesting a verified
        // result must never need another reservation or deadline check.
        long retained = branch.witnessWorkspace();
        Incumbent<K> candidate = new Incumbent<>(branch.plan, branch.preference, branch.witnessExecutions, retained);
        branch.transferWorkspace(retained);
        if (best == null) {
            best = candidate;
            outcomes.select(candidate.plan());
            firstWitnessWork = service.work();
            firstWitnessNanos = System.nanoTime();
            budget.note("integer_counts_first", "work=" + service.work() + "; elapsed_ms=" + (firstWitnessNanos - started) / 1_000_000.0 +
                    "; branches=" + branches + "; result=" + branch.plan.status());
        } else {
            var previous = best;
            best = candidate;
            outcomes.select(candidate.plan());
            budget.release(previous.memory());
        }
    }

    private void enqueue(List<ExactLinearProgram.Constraint> constraints) {
        enqueue(constraints, null);
    }

    private boolean stepShell() {
        long before = budget.threadTicks();
        try {
            if (shellProbe != null) {
                shellProbe.run(List.of(), List.of(), List.of(), null, CountPortfolioPolicy.Mode.FIRST_WITNESS,
                        stopped::get);
            } else if (shellProposal == null) {
                if (shell == null) {
                    shell = CountShellCompilation.create(model, target);
                    if (shell == null) {
                        closeShell();
                        return false;
                    }
                }
                if (!shell.step()) return false;
                if (!shell.targetPeeled()) {
                    closeShell();
                    return false;
                }
                nextShellProposal();
                return false;
            } else {
                if (!shellProposal.step()) return false;
                var witness = shellProposal.witness();
                if (witness == null) {
                    nextShellProposal();
                    return false;
                }
                shellProbe = proposal(shellProposal.counts(), witness);
                shellProposal.close();
                shellProposal = null;
            }
        } finally {
            shellWork += shellCharges.add(budget, before);
            service.account(before);
        }
        if (shellProbe.state == IntegerCountBranch.State.OPEN) return false;
        boolean found = shellProbe.state == IntegerCountBranch.State.FOUND;
        if (found) retain(shellProbe);
        budget.note("count_shell_probe", "peeled=" + shell.peeled() + "; witness=" + found + "; work=" + shellWork);
        closeShell();
        return found && finish(false);
    }

    private void nextShellProposal() {
        var previous = shellProposal;
        if (previous != null) previous.close();
        shellProposal = null;
        if (previous instanceof CountShellSearch<?>) {
            closeShell();
            return;
        }
        if (previous == null) shellProposal = CountForkJoin.create(model, shell);
        if (shellProposal == null && !(previous instanceof CountRendezvous<?>))
            shellProposal = CountRendezvous.create(model, shell);
        if (shellProposal == null) {
            // Fork and rendezvous also contribute a physical order. Only
            // suppress a duplicate generic projection of the active root.
            var root = frontier.single();
            if (root != null && root.ownsPartition && root.current.isEmpty() && shell.alreadyFixed(root.lower, root.upper))
                closeShell();
            else shellProposal = new CountShellSearch<>(model, shell);
        }
    }

    private void closeShell() {
        if (shellLane != null) shellLane.finish();
        shellLane = null;
        if (shellProbe != null) shellProbe.close();
        shellProbe = null;
        if (shellProposal != null) shellProposal.close();
        shellProposal = null;
        if (shell != null) shell.close();
        shell = null;
    }

    private void prepareReachability() {
        reachabilityAttempted = true;
        if (!compileRecovery || !budget.algorithmEnabled("count_reachability")) return;
        long before = budget.threadTicks();
        long service = budget.turnTicks();
        try {
            reachability = CountReachability.create(model);
            if (reachability != null) {
                long setup = budget.turnTicks() - service;
                originalState = lanes.add(reachability, "count_reachability", setup, setup);
            }
        } finally {
            accountReachability(before);
        }
    }

    private void accountReachability(long before) {
        reachabilityWork += reachabilityCharges.add(budget, before);
        service.account(before);
    }

    private void waitForReachability(long bytes) {
        reachabilityRequest = bytes;
        originalState.ready(false);
    }

    private boolean stepReachability() {
        boolean exhausted = false;
        long before = budget.threadTicks();
        try {
            if (reachabilityProbe == null) {
                if (reachability.stepOrPark(this::waitForReachability)) {
                    if (reachability.result() == BackwardCoverability.Result.CLOSED) {
                        // This proves the original execution problem, not its
                        // state equation. Never publish an empty count conflict
                        // or let a restricted branch/view export this result.
                        outcomes.proveOriginal();
                    } else if (reachability.result() == BackwardCoverability.Result.WITNESS) {
                        reachabilityProbe = proposal(reachability.counts(), reachability.witness());
                        // A coverability witness still owes forced production,
                        // seed preservation and original-recipe verification.
                    }
                    exhausted = reachabilityProbe == null;
                }
            } else reachabilityProbe.run(List.of(), List.of(), List.of(), null,
                    CountPortfolioPolicy.Mode.FIRST_WITNESS, stopped::get);
        } finally {
            accountReachability(before);
        }
        boolean found = reachabilityProbe != null && reachabilityProbe.state == IntegerCountBranch.State.FOUND;
        if (found) retain(reachabilityProbe);
        if (exhausted || reachabilityProbe != null && reachabilityProbe.state != IntegerCountBranch.State.OPEN) {
            budget.note("count_reachability", "closed=" + partitionComplete() + "; verified_witness=" + found + "; work=" + reachabilityWork);
            closeReachability();
            if (partitionComplete() || found) return finish(partitionComplete());
        }
        return false;
    }

    private void closeReachability() {
        reachabilityRequest = 0;
        if (originalState != null) originalState.finish();
        originalState = null;
        if (reachabilityProbe != null) reachabilityProbe.close();
        reachabilityProbe = null;
        if (reachability != null) reachability.close();
        reachability = null;
    }

    private void enqueueRepair() {
        repairScheduled = true;
        var branch = new IntegerCountBranch<>(model, execution, target, amount, stock, seeds, external, preserve, force, budget, started, List.of(), scheduleContinuations);
        branch.compileRecovery = compileRecovery;
        try {
            if (branch.state != IntegerCountBranch.State.OPEN) return;
            branch.initialized = true;
            branch.partitioned = true;
            branch.repairAssist = true;
            branch.supportSearch = CountSupportSearch.allSources(model, budget);
            if (branch.supportSearch.result() == CountSupportSearch.Result.UNKNOWN) return;
            // This is an optional witness/proof aid. The existing count branches
            // retain their original subspaces and prove nothing from its cutoff.
            frontier.prioritize(branch);
            branches++;
            branch = null;
        } finally {
            if (branch != null) branch.close();
        }
    }

    /** A scheduling estimate. Immutable metadata is enough; the child still
     * pays for and validates its own propagation, domain and physical check. */
    private void enqueuePortfolio() {
        portfolioScheduled = true;
        // A split or unresolved root is the signal for independent searches.
        // Queue descriptors only. Workspace is acquired when a branch runs.
        int offered = 0;
        for (var role : CountBranchRole.COMPANIONS) {
            if (!budget.algorithmEnabled(role.id) || role.proofOnly() && !CountAlgorithm.VIEWS.enabled(budget)) continue;
            var branch = new IntegerCountBranch<>(model, execution, target, amount, stock, seeds, external,
                    preserve, force, budget, started, List.of(), scheduleContinuations);
            if (branch.state != IntegerCountBranch.State.OPEN) {
                branch.close();
                continue;
            }
            branch.prepareCompanion(role);
            if (role.proofOnly()) budget.note("count_proof_task", "scope=full_root");
            // Distinct algorithms, same explicit root scope. Their certified
            // conflicts and checked witnesses use the existing merge protocol;
            // a local cutoff cannot close the primary search's pending space.
            frontier.add(branch);
            branches++;
            offered++;
        }
        budget.note("count_portfolio", "offered=" + offered + "; root_split=" + rootSplit +
                "; shared_order_budget; original_view_retained");
        sharedFrontier |= offered > 0;
    }

    private void enqueue(List<ExactLinearProgram.Constraint> constraints, IntegerCountBranch<K> parent) {
        // Pending assumptions are lightweight and explicitly memory charged.
        // Only a bounded number of workspaces are resident; the cumulative
        // number of already closed branches is not a reason to drop siblings.
        var branch = new IntegerCountBranch<>(model, execution, target, amount, stock, seeds, external, preserve, force, budget, started, constraints, scheduleContinuations);
        branch.branchHistory = branchHistory;
        branch.commonCompilationWork = compilationWork;
        branch.compileRecovery = compileRecovery;
        branches++;
        boolean ordinary = parent == null || parent.ownsPartition;
        if (branch.state != IntegerCountBranch.State.OPEN) {
            if (ordinary) unresolved = true;
            branch.close();
        } else {
            try {
                if (parent != null && parent.sharedBounds != null) branch.inheritedBounds = parent.sharedBounds.retain();
                if (parent != null) branch.inheritHint(parent);
                if (parent != null && parent.sharedBasis != null) {
                    branch.inheritedBasis = parent.sharedBasis.retain();
                    branch.inheritedBasisOriginal = parent.sharedBasisOriginal;
                    branch.inheritedCoordinates = parent.reduction.coordinates();
                }
                branch.publisher = this;
                branch.ownsPartition = ordinary;
                if (ordinary) outstanding.incrementAndGet();
                frontier.add(branch);
                sharedFrontier |= parent != null;
            } catch (RuntimeException | Error failure) {
                branch.close();
                throw failure;
            }
        }
    }

    private boolean settled() {
        return outcomes.latest().revision() != 0;
    }

    private void collectCompleted() {
        if (released.get()) return;
        // A global deadline can expire between parallel completion and the next
        // coordinator slice. Recover already verified witnesses before cleanup.
        if (running != null && running.isDone()) {
            try {
                harvest(false);
            } catch (PlanningBudget.Exhausted ignored) {
                // Only the interrupted owner's caller classifies this limit.
            } catch (RuntimeException failure) {
                if (!settled()) throw failure;
                PlanRetention.secondaryFailure(budget, "count_sibling", failure);
            }
        }
        if (running == null && !dispatched.isEmpty()) collectSettled(dispatched);
    }

    // Observe a hard stop immediately, even when a different worker has not
    // drained yet. Keep the scheduler's precedence for competing failures.
    private synchronized void recordSignal(Throwable failure) {
        var cause = PlanRetention.cause(failure);
        if (PlanRetention.severity(cause) > PlanRetention.severity(terminalSignal))
            terminalSignal = cause;
    }

    private void checkPublication() {
        var join = running;
        var signal = terminalSignal;
        if (signal != null) PlanRetention.checkSignal(signal);
        if (join != null && join.isCompletedExceptionally()) {
            try { join.join(); }
            catch (RuntimeException failure) {
                PlanRetention.checkSignal(failure);
                if (!released.get() && !settled() &&
                        PlanRetention.exhaustion(failure) == null) {
                    budget.checkCancellation();
                    throw failure;
                }
            }
        }
        budget.checkCancellation();
    }

    /** Nonblocking reads. Only the coordinator can consume a worker barrier. */
    GraphPlan<K> confirmedPlan() {
        checkPublication();
        return outcomes.latest().plan();
    }

    boolean confirmedInfeasible() {
        checkPublication();
        return partitionComplete();
    }

    // Once step has delivered a stop, the historical result remains
    // inspectable. A live wave may still hold an unobserved hard stop.
    GraphPlan<K> result() {
        return running == null ? outcomes.latest().plan() : confirmedPlan();
    }

    boolean infeasible() {
        return running == null ? partitionComplete() : confirmedInfeasible();
    }

    private boolean finish(boolean proved) {
        complete = true;
        if (proved && !unresolved && outstanding.get() == 0 && !settled()) outcomes.proveOriginal();
        budget.note("integer_counts", "branches=" + branches + "; slices=" + rounds + "; suspended=" + suspensions +
                "; peak_width=" + peakWidth + "; descents=" + descents + "; steals=" + steals +
                "; work=" + service.work() + "; incumbent_bytes=" + (best == null ? 0 : best.memory()) +
                "; bound_prunes=" + boundPrunes + "; unresolved=" + unresolved + "; witness=" + (best != null) +
                "; first_work=" + firstWitnessWork + "; improvement_work=" + (firstWitnessWork < 0 ? 0 : service.work() - firstWitnessWork) +
                "; improvement_ms=" + (firstWitnessWork < 0 ? 0 : (System.nanoTime() - firstWitnessNanos) / 1_000_000.0));
        choiceConflicts.report();
        materialConflicts.report();
        try {
            if (exchange != null) exchange.publish();
        } catch (PlanningBudget.Exhausted exhausted) {
            // A final same-order exchange cannot revoke a settled result
            // when the shared deadline has just expired.
            budget.note("count_cache", "finished_result_retained; optional_publish_limit=" + exhausted.limit());
        } catch (RuntimeException fault) {
            if (!settled()) throw fault;
            PlanRetention.secondaryFailure(budget, "count_cache", fault);
        } finally {
            close();
        }
        return true;
    }

    @Override
    public void close() {
        PlanningWave pending;
        synchronized (this) {
            if (!stopped.compareAndSet(false, true)) return;
            pending = running;
        }
        PlanningWave.releaseAfter(pending, this::release);
    }

    private void release() {
        if (!released.compareAndSet(false, true)) return;
        closeReplays();
        lanes.finish();
        releaseSources();
        orderModel = null;
        if (building != null) {
            building.close();
            building = null;
        }
        service.close();
        // close() reaches here only after the workers drain. Drop the
        // completed batch without keeping all of its branch objects alive.
        var join = running;
        if (join != null && join.isCompletedExceptionally()) {
            try { join.join(); }
            catch (RuntimeException failure) { recordSignal(failure); }
        }
        running = null;
        closeShell();
        closeReachability();
        frontier.close();
        dispatched.forEach(IntegerCountBranch::close);
        dispatched = List.of();
        if (!borrowed && model != null && (proofs == null || proofs.model != model)) model.close();
        if (execution != null) execution.close();
        choiceConflicts.close();
        materialConflicts.close();
        if (branchHistory != null) branchHistory.close();
        if (scheduleContinuations != null) scheduleContinuations.close();
        if (best != null) budget.release(best.memory());
    }

    CountPaymentExchange<K> exchange(GraphPlan<K> receipt) {
        var source = paymentSource();
        if (source == null) return null;
        return new CountPaymentExchange<>(model, receipt, budget, source.parentCount(), rank -> {
            // A count turn may revise or retire the population. Only copy
            // points from the current full coordinates while workers are idle.
            var current = paymentSource();
            return current == null || rank >= current.parentCount() ? null : current.parentPoint(rank);
        });
    }

    private CountPackingPopulation paymentSource() {
        if (complete || stopped.get() || released.get() || running != null ||
                frontier.size() != 1) return null;
        var branch = frontier.single();
        if (branch.state != IntegerCountBranch.State.OPEN || !branch.role.primary() || branch.viewSearch == null) return null;
        return branch.viewSearch.paymentSource();
    }
}
