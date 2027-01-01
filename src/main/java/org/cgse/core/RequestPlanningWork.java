// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.ref.WeakReference;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * One order's solve, craft-less probes, retained feasible result and bounded
 * FULL/ACYCLIC primary solves. Catalog capture and host-specific plan assembly stay outside.
 */
public final class RequestPlanningWork<K> implements PlanningScheduler.Cursor<GraphPlan<K>> {

    /** Caller-owned, immutable handoff for one completed request, not a global cache. */
    public static final class ReuseCandidate<K> {
        private final GraphPlan<K> plan;
        private final PlanReuseScope<K> scope;
        private final PlanReuseScope.Verified<K> verified;

        private ReuseCandidate(GraphPlan<K> plan, PlanReuseScope<K> scope, PlanReuseScope.Verified<K> verified) {
            this.plan = plan;
            this.scope = scope;
            this.verified = verified;
        }
    }

    public record FallbackReport<K>(K target, long amount, PlanningStatus trigger,
                                    PlanningStatus status, long nodes, long elapsedNanos) {}

    /** Cache service is reported separately from the two hard order ledgers. */
    public record CacheReport(PlanningBudget.CacheWork primary, PlanningBudget.CacheWork fallback) {}

    /** Operation-local instance identifiers and debits are scoped to each independent attempt. */
    public record AlgorithmReport(AlgorithmMetrics primary, AlgorithmMetrics fallback) {}

    /** Both solve accounts remain explicit; legacy field names preserve the host API. */
    public record CostReport(PlanningBudget.Metrics primary, PlanningCostTrace.Snapshot primaryPipeline,
                             PlanningBudget.Metrics fallback, PlanningCostTrace.Snapshot fallbackPipeline) {
        public long totalSearchWork() { return primary.searchWork() + (fallback == null ? 0 : fallback.searchWork()); }
        public long totalCompilationWork() { return primary.compilationWork() + (fallback == null ? 0 : fallback.compilationWork()); }
    }

    /** A refill witness alone never establishes that all funded routes were impossible.
     * A stopped optimization can coexist with a completed proof or an accepted preview. */
    public record AttemptReport(GraphMode mode, PlanningStatus status,
                                PlanningStatus.Stop lastObservedLimit, long elapsedNanos,
                                long cachePreparationWork, long peakReservedBytes) {}

    /** Null fields are attempts which have not ended, or were never started. */
    public record Attempts(AttemptReport primary, AttemptReport fallback) {
        public long totalElapsedNanos() {
            long a = primary == null ? 0 : primary.elapsedNanos();
            long b = fallback == null ? 0 : fallback.elapsedNanos();
            return a > Long.MAX_VALUE - b ? Long.MAX_VALUE : a + b;
        }
    }

    private final GraphCompiler<K> compiler;
    private final K target;
    private final PlanChannel<K> outcomes;
    private final PlanningSubmission.Clock delivery = new PlanningSubmission.Clock();

    PlanningSubmission.Clock deliveryClock() { return delivery; }

    /** Includes kernel timings for synchronous work. Host receipt requires submitProgressive. */
    public PlanningSubmission.Timing timing() { return delivery.snapshot(); }

    /** Read the last admitted evidence without driving or finishing the search. */
    public PlanningSnapshot<K> latest() { return outcomes.latest(); }

    /** Observe this channel without retaining the mutable search or its resources. */
    public PlanningSnapshot.Source<K> updates() { return outcomes; }

    private final long amount;
    private final boolean craftLess;
    private final String strategy;
    private final PlanningBudget budget;
    private final GraphJobRuntime.ReplanCheckpoint<K> checkpoint;
    private final boolean preserve;
    private final boolean fallbackEnabled;
    private final boolean boundedAlternatives;
    private final BooleanSupplier cancelled;
    private final Consumer<FallbackReport<K>> fallbackReporter;
    private final Set<K> emitable;
    private Map<K, Long> available;
    private final CatalystPolicy catalysts;
    private boolean directEmission;
    private boolean unavailableTarget;
    private final java.math.BigInteger capturedTargetStock;
    private final Map<K, Long> recoverySeeds;
    private PlanReuseScope<K> requestScope;
    private CapturedCatalog<K> capturedCatalog;
    private PlanningScheduler.Work<GraphPlan<K>> current;
    private boolean originalInventoryProof;
    private GraphPlan<K> selected;
    private boolean currentIncomplete, selectedIncomplete;
    private GraphPlan<K> reuseCandidate;
    private PlanReuseScope.Match<K> scopeMatch;
    private CapturedDeclarations declarations;
    private int configuredReads;
    private boolean reuseAttempted, preparedSuffix, localRebind;
    private ReplanProposal<K> suffix;
    private final boolean productionOrder;
    private volatile boolean completed;
    private boolean partialSearch, tryEstimate, tryNeighbor;
    private boolean fallbackAttempted, fallbackMode;
    private PlanningScheduler.Work<GraphPlan<K>> fallbackWork;
    private JitIndexBuild<K> index;
    private volatile PlanningBudget fallbackBudget;
    private GraphMode firstMode = GraphMode.FULL;
    private AttemptReport firstReport, secondReport;
    private PlanningStatus.Stop firstStop, secondStop;
    private PlanningStatus secondResult;
    private PlanningStatus fallbackTrigger;
    // An active ACYCLIC attempt can still supply a witness. Otherwise the
    // original failure outlives the child, including after close().
    private RuntimeException primaryFailure;
    private Throwable terminalSignal;
    private boolean advancing, started, closed, expandAllocations;

    /** Also explore mixed lots across sources within the selected domain.
     * Continues under the ordinary request budget. Neither a completed
     * attempt nor a proof on one word establishes frontier completeness. */
    public RequestPlanningWork<K> exploreRefillAllocations() {
        requireConfigurable();
        expandAllocations = true;
        return this;
    }

    private void requireConfigurable() {
        if (started || closed || primaryFailure != null) throw new IllegalStateException("Planning already started");
    }

    private void enter() {
        if (terminalSignal != null) PlanRetention.checkSignal(terminalSignal);
        started = true;
        checkRequestCancellation();
        // Terminal failure replay, like result(), survives retirement.
        if (primaryFailure != null && fallbackWork == null) throw primaryFailure;
        if (closed) throw new IllegalStateException("Closed planning request");
    }
    private long low, high, middle, estimatedAmount;

    public RequestPlanningWork(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                               Set<K> emitable, GraphJobRuntime.ReplanCheckpoint<K> checkpoint,
                               boolean preserve, boolean craftLess, String strategy, CatalystPolicy catalysts,
                               boolean fallbackEnabled, boolean boundedAlternatives, PlanningBudget budget,
                               BooleanSupplier cancelled, Consumer<FallbackReport<K>> fallbackReporter) {
        this(compiler, null, target, amount, stock, emitable, checkpoint, preserve, craftLess, strategy, catalysts,
                fallbackEnabled, boundedAlternatives, budget, cancelled, fallbackReporter);
    }

    /** A symbolic request can start without a Cartesian compiler or a temporary target-stock policy. */
    public RequestPlanningWork(GraphCompiler<K> compiler, CapturedCatalog<K> catalog, K target, long amount, Map<K, Long> stock,
                               Set<K> emitable, GraphJobRuntime.ReplanCheckpoint<K> checkpoint,
                               boolean preserve, boolean craftLess, String strategy, CatalystPolicy catalysts,
                               boolean fallbackEnabled, boolean boundedAlternatives, PlanningBudget budget,
                               BooleanSupplier cancelled, Consumer<FallbackReport<K>> fallbackReporter) {
        if (compiler == null && catalog == null) throw new IllegalArgumentException("Missing recipe catalog");
        this.compiler = compiler;
        this.capturedCatalog = catalog;
        if (catalog == null) firstMode = compiler.mode();
        this.target = target;
        this.amount = amount;
        this.outcomes = new PlanChannel<>(amount, budget, delivery);
        productionOrder = checkpoint != null && checkpoint.previous() != null && checkpoint.previous().producingTarget();
        if (productionOrder && emitable.contains(target)) {
            emitable = new java.util.LinkedHashSet<>(emitable);
            emitable.remove(target);
        }
        this.emitable = PlanningInventory.externalSnapshot(emitable, target);
        this.checkpoint = checkpoint;
        this.preserve = preserve;
        this.craftLess = craftLess;
        this.strategy = strategy;
        this.catalysts = catalysts;
        this.fallbackEnabled = fallbackEnabled;
        this.boundedAlternatives = boundedAlternatives;
        outcomes.input(scope());
        currentIncomplete = selectedIncomplete = boundedAlternatives || firstMode == GraphMode.ACYCLIC;
        this.budget = budget;
        this.cancelled = cancelled;
        this.fallbackReporter = fallbackReporter;
        configureTarget();
        // Reattaching a catalog can change whether the target is emitted
        // directly. Preserve it from the very same capture as all inputs.
        var network = checkpoint == null ? PlanningInventory.snapshot(stock) : stock;
        capturedTargetStock = checkpoint == null ? PlanningInventory.exactAmount(network, target) : java.math.BigInteger.ZERO;
        // An already dispatched target can satisfy the outstanding delivery.
        // The network's own target must not replace the customer's order.
        available = checkpoint != null && checkpoint.inventory() != null
                ? checkpoint.inventory().availability(network, productionOrder ? target : null)
                : PlanningInventory.availability(network, checkpoint == null ? Map.of() : checkpoint.forecast(),
                directEmission && checkpoint == null ? target : null);
        recoverySeeds = PlanningInventory.snapshot(checkpoint == null ? Map.of() : checkpoint.recoverySeeds());
        updateReuseScope();
    }

    private void configureTarget() {
        boolean emitted = checkpoint == null && emitable.contains(target);
        // Only direct emission affects availability before submission. For
        // ordinary captured orders use the index built by the actual solve.
        boolean check = emitted || checkpoint == null && craftLess && capturedCatalog == null;
        boolean produced = true;
        if (check) {
            configuredReads++;
            produced = capturedCatalog == null ? compiler.hasRegisteredProducer(target) :
                    capturedCatalog.hasPotentialProducer(target, budget);
        }
        directEmission = emitted && !produced;
        unavailableTarget = !emitted && !produced;
    }

    private void updateReuseScope() {
        outcomes.capture(capturedCatalog != null ? null : CapturedProof.Subject.fixed(compiler,
                new CapturedBounds.Order<>(target, amount, available, emitable, recoverySeeds, checkpoint == null && !directEmission),
                preserve, firstMode, !boundedAlternatives));
        requestScope = new PlanReuseScope<>(target, amount, preserve, craftLess, strategy, catalysts,
                checkpoint == null && !directEmission, checkpoint != null, fallbackEnabled, boundedAlternatives, firstMode,
                this.emitable, recoverySeeds);
        // A later catalog can change direct emission into a forced order.
        if (scopeMatch != null && !scopeMatch.compatible(requestScope)) declineReuse();
    }

    private void declineReuse() {
        var reason = scopeMatch.rejection();
        reuseCandidate = null;
        scopeMatch = null;
        budget.note("plan_reuse", "declined; reason=" + reason);
    }

    /**
     * Retain the whole captured candidate domain, not only the compiler's first
     * concrete window. Configure before submitting this request. The compiler
     * is not substituted for the captured catalog during the ACYCLIC attempt.
     */
    public RequestPlanningWork<K> capturedCatalog(CapturedCatalog<K> catalog) {
        requireConfigurable();
        if (java.util.Objects.requireNonNull(catalog) == capturedCatalog) return this;
        capturedCatalog = catalog;
        outcomes.input(scope());
        boolean emittedBefore = directEmission;
        configureTarget();
        if (checkpoint == null && emittedBefore != directEmission) {
            var updated = new java.util.LinkedHashMap<>(PlanningInventory.exactAmounts(available));
            if (directEmission || capturedTargetStock.signum() <= 0) updated.remove(target);
            else updated.put(target, capturedTargetStock);
            available = PlanningInventory.exactSnapshot(updated);
        }
        updateReuseScope();
        return this;
    }

    /** Immutable captured availability used for extraction accounting after planning. */
    public Map<K, Long> availability() {
        return available;
    }

    /** An explicit witness for this refresh; every current obligation is revalidated. */
    public RequestPlanningWork<K> reuseCandidate(GraphPlan<K> previous) {
        requireConfigurable();
        scopeMatch = null;
        reuseCandidate = previous;
        return this;
    }

    /** Use a prior request only when all captured request policies still match. */
    public RequestPlanningWork<K> reuseCandidate(ReuseCandidate<K> previous) {
        requireConfigurable();
        reuseCandidate = previous == null ? null : previous.plan;
        scopeMatch = previous == null ? null : new PlanReuseScope.Match<>(previous.scope, previous.verified);
        if (scopeMatch != null && !scopeMatch.compatible(requestScope)) declineReuse();
        return this;
    }

    /** No handle is exported for failed, incomplete or reduced-amount requests. */
    public ReuseCandidate<K> reuseCandidate() {
        if (!completed || selected == null || !selected.status().executable() || selected.amount() != amount) return null;
        var evidence = latest();
        var receipt = evidence.receipt();
        // Only the request's own verified publication can authorize a
        // transfer. A proposal, a replan and a subset solve still need replay.
        boolean transfer = checkpoint == null && firstMode == GraphMode.FULL && !fallbackAttempted &&
                !partialSearch && !evidence.status().originalInfeasible() && receipt != null &&
                receipt.mode() == GraphMode.FULL && receipt.fixed() == (capturedCatalog == null) &&
                receipt.matches(selected);
        var verified = transfer ? new PlanReuseScope.Verified<>(new WeakReference<>(source()), available,
                capturedTargetStock, expandAllocations) : null;
        return new ReuseCandidate<>(selected, requestScope, verified);
    }

    private Object source() { return capturedCatalog == null ? compiler : capturedCatalog; }

    /**
     * Return a provisional retry for a verified conditional preview without
     * scanning the caller's stock. Submit it with {@link #reuseCandidate(ReuseCandidate)}.
     * The next request checks the recorded inputs in slices on its own frozen
     * inventory and must fund and verify the word before publication.
     * The old preview and its receipts keep their original inventory.
     */
    public ReuseCandidate<K> retryCandidate() {
        if (!completed || firstMode != GraphMode.FULL || fallbackAttempted || partialSearch ||
                selected == null || selected.status().executable() || selected.amount() != amount ||
                !verifiedRefill(selected, selectedIncomplete) || selected.missingExact().isEmpty()) return null;
        return new ReuseCandidate<>(selected, requestScope, null);
    }

    /**
     * Synchronous compatibility check. Returns null when the supplied stock
     * cannot cover the preview or the input key count exceeds 1024. Use
     * {@link #retryCandidate()} to defer the check without a width limit.
     * No forecast from the previous order counts as fresh inventory.
     */
    public ReuseCandidate<K> retryCandidate(Map<K, Long> freshStock) {
        var proposal = retryCandidate();
        if (proposal == null) return null;
        if (selected.initialExact().size() > 1024) return null;
        var inputs = new PlanReuseScope.Inputs<>(selected);
        while (inputs.hasNext()) if (!inputs.matches(freshStock, emitable)) return null;
        return proposal;
    }

    /** Select the initial domain before submitting. Explicit ACYCLIC never starts another attempt. */
    public RequestPlanningWork<K> graphMode(GraphMode mode) {
        requireConfigurable();
        if (mode == GraphMode.FULL && capturedCatalog == null && compiler.mode() != mode)
            throw new IllegalArgumentException("A restricted compiler cannot recover the FULL search model");
        firstMode = java.util.Objects.requireNonNull(mode);
        outcomes.input(scope());
        currentIncomplete = selectedIncomplete = boundedAlternatives || mode == GraphMode.ACYCLIC;
        if (mode == GraphMode.ACYCLIC) reuseCandidate = null;
        updateReuseScope();
        return this;
    }

    public GraphMode graphMode() { return firstMode; }

    public Attempts attempts() { return new Attempts(firstReport, secondReport); }

    /** The second account appears only if an independent recovery was started. */
    public CacheReport cacheCosts() {
        var other = fallbackBudget;
        return new CacheReport(budget.cacheWork(), other == null ? null : other.cacheWork());
    }

    /** Request a live or final snapshot. Enable detailed collection on the primary account before submission. */
    public AlgorithmReport algorithms() {
        var other = fallbackBudget;
        return new AlgorithmReport(budget.algorithmMetrics(), other == null ? null : other.algorithmMetrics());
    }

    private PlanningStatus.Model scope() {
        if (firstMode == GraphMode.ACYCLIC || fallbackMode) return PlanningStatus.Model.RESTRICTED;
        return (capturedCatalog != null ? !capturedCatalog.completeInput() : boundedAlternatives)
                ? PlanningStatus.Model.INCOMPLETE : PlanningStatus.Model.COMPLETE;
    }

    private static PlanningStatus terminal(PlanningStatus outcome, PlanningStatus.Stop stop, PlanningStatus.Model model) {
        if (outcome == null) outcome = PlanningStatus.stopped(PlanningStatus.Stop.CLOSED);
        if (stop == null) stop = outcome.stop();
        return outcome.in(model).withRun(stop == PlanningStatus.Stop.NONE ? PlanningStatus.Stop.COMPLETED : stop);
    }

    void reject(PlanningBudget.Exhausted refusal) {
        if (!completed && primaryFailure == null) primaryFailure = refusal;
    }

    private void recordFirst(PlanningStatus outcome) {
        if (firstReport != null) return;
        var state = terminal(outcome, firstStop, scope());
        if (firstMode == GraphMode.FULL && state.model() == PlanningStatus.Model.COMPLETE &&
                (latest().status().originalInfeasible() || originalInventoryProof || state.originalInfeasible())) {
            if (!latest().status().originalInfeasible()) outcomes.proveOriginal();
            state = state.proven();
        }
        firstReport = new AttemptReport(firstMode, state,
                budget.lastObservedLimit(), PlanRetention.reportedElapsed(budget, budget),
                budget.cachePreparationWork(), budget.peakBytes());
    }

    private void checkRequestCancellation() {
        if (fallbackBudget != null && fallbackBudget.explicitlyCancelled() ||
                budget.requestCancelled(cancelled))
            throw new CancellationException("Graph planning cancelled");
    }

    public boolean fallbackMode() {
        return fallbackMode;
    }

    /** Fallback fields are null until an attempted fallback finishes (including a budget exit). */
    public CostReport costs() {
        // The owner may review sources on the winning account after search ends.
        var reviewed = secondReport == null ? null : fallbackBudget;
        return new CostReport(budget.metrics(), budget.pipelineMetrics(),
                reviewed == null ? null : reviewed.metrics(), reviewed == null ? null : reviewed.pipelineMetrics());
    }

    @Override
    public TaskTransition resume(PlanningScheduler.Slice slice) {
        if (completed) return TaskTransition.FINISHED;
        try {
            enter();
            if (index != null) return advanceIndex(slice);
            var transition = fallbackWork == null ? resumePrimary(slice) : advanceFallback(slice);
            // A settled word does not need another queue wait just to check
            // whether its fixed execution index is already present.
            return index == null ? transition : TaskTransition.RUNNABLE;
        } catch (RuntimeException | Error failure) {
            abortIfTerminal(failure);
            throw failure;
        }
    }

    private void abortIfTerminal(Throwable failure) {
        var stop = PlanRetention.cause(failure);
        if (PlanRetention.severity(stop) == 0) {
            if (primaryFailure != null && fallbackWork == null && firstReport != null)
                outcomes.finish(firstReport.status());
            return;
        }
        // Direct callers can retry either public entry after a one-shot
        // signal. Never resume a cursor in the middle of a failed mutation.
        terminalSignal = stop;
        outcomes.abort(stop);
        releaseIndex();
        PlanRetention.checkSignal(stop);
    }

    private TaskTransition resumePrimary(PlanningScheduler.Slice slice) {
        advancing = true;
        try {
            return advancePrimary(slice);
        } catch (RuntimeException failure) {
            var limit = PlanRetention.exhaustion(failure);
            if (limit == null) return TaskTransition.boundary(interruptedProbe(failure, budget));
            limited(limit);
            return TaskTransition.boundary(completed);
        } finally {
            advancing = false;
        }
    }

    private TaskTransition advancePrimary(PlanningScheduler.Slice slice) {
        if (!preparedSuffix) {
            // Configuration may inspect the immutable target index to expose
            // availability before submission. Do not start the clock there.
            if (configuredReads != 0) {
                budget.cacheScans(configuredReads);
                configuredReads = 0;
            }
            if (scopeMatch != null) {
                if (slice != null && !slice.nextUncharged()) return TaskTransition.YIELDED;
                if (!scopeMatch.step(requestScope, source(), available, capturedTargetStock, expandAllocations,
                        reuseCandidate, budget))
                    return TaskTransition.RUNNABLE;
                if (scopeMatch.exact()) return transferVerified();
                declarations = scopeMatch.declarations();
                if (!scopeMatch.accepted()) declineReuse();
                else if (!reuseCandidate.status().executable()) {
                    // Only a private preview handle reaches this point. Its
                    // provisional word has no transferable funding receipt.
                    reuseCandidate = budget.algorithmEnabled(PlanReuseVerification.ID)
                            ? reuseCandidate.fundedForVerification() : null;
                }
                scopeMatch = null;
                return TaskTransition.RUNNABLE;
            }
            if (checkpoint != null && checkpoint.previous() != null && reuseCandidate == null &&
                    firstMode == GraphMode.FULL && budget.algorithmEnabled(PlanReuseVerification.ID)) {
                if (suffix == null) suffix = new ReplanProposal<>(checkpoint, capturedCatalog == null ? compiler : null,
                        available, emitable, catalysts, budget);
                if (slice != null && !slice.nextUncharged()) return TaskTransition.YIELDED;
                if (!suffix.step()) return TaskTransition.RUNNABLE;
                reuseCandidate = suffix.result();
                localRebind = reuseCandidate != null;
                if (!localRebind || capturedCatalog != null) releaseSuffix();
            }
            preparedSuffix = true;
        }
        if (current == null) {
            try {
                current = calculation(amount);
                // Install the trial owner before transferring any reservation.
                if (suffix != null && current instanceof CatalystPlanningWork<K> trials)
                    trials.attachReplan(suffix);
            } finally {
                releaseSuffix();
            }
        }
        var transition = current.resume(slice);
        if (!transition.finished()) return transition;
        GraphPlan<K> candidate = scopedPreview(current.result(), currentIncomplete);
        recordStop(budget, candidate.status().stop());
        recordOrdinaryProof();
        if (consumeProbe(candidate, currentIncomplete, budget)) return TaskTransition.boundary(finish());
        var previous = current;
        current = null;
        previous.close();
        current = calculation(middle);
        return TaskTransition.YIELDED;
    }

    /** Publish the same immutable execution under fresh request accounting.
     * As for a replay, the handle does not transfer alternative or optimality claims. */
    private TaskTransition transferVerified() {
        budget.cacheScan();
        checkRequestCancellation();
        if (capturedCatalog != null) {
            var order = new CapturedBounds.Order<>(target, amount, available, emitable, recoverySeeds, !directEmission);
            outcomes.capture(capturedCatalog.proofSubject(order, preserve, firstMode));
        }
        selected = reuseCandidate.reported(PlanningStatus.funded(),
                budget.nodes(), PlanRetention.reportedElapsed(budget, budget));
        reuseCandidate = null;
        scopeMatch = null;
        budget.attribute(selected, PlanReuseVerification.ID);
        var observation = budget.observeCandidate(PlanningBudget.CandidateOrigin.PLAN_REUSE);
        if (observation != null) observation.finish(PlanningBudget.CandidateOutcome.ACCEPTED);
        budget.note("plan_reuse", "accepted; identical_request");
        budget.phase(PlanningBudget.Phase.COMPLETE);
        return TaskTransition.boundary(finish());
    }

    private void releaseSuffix() {
        var retiring = suffix;
        suffix = null;
        if (retiring != null) retiring.close();
    }

    private void recordOrdinaryProof() {
        if (!partialSearch && firstMode == GraphMode.FULL && current instanceof CatalystPlanningWork<?> work) {
            if (!currentIncomplete) originalInventoryProof |= work.originalProofComplete();
        }
    }

    /** Shared quantity probes stay within their mode and keep its cumulative allowance. */
    private boolean consumeProbe(GraphPlan<K> candidate, boolean incomplete, PlanningBudget account) {
        if (!partialSearch) {
            selected = candidate;
            selectedIncomplete = incomplete;
            if (selected.status().executable() || unavailableTarget || !craftLess || selected.missingExact().isEmpty() || account.workRejected()) return true;
            partialSearch = true;
            low = 1;
            high = amount - 1;
            estimatedAmount = estimateAmount(candidate);
            tryEstimate = estimatedAmount > 1;
            middle = 1;
        } else {
            if (candidate.status().executable()) {
                selected = candidate;
                selectedIncomplete = incomplete;
                low = middle + 1;
            } else if (candidate.missingExact().isEmpty() || candidate.status().conditionalPreview()) {
                account.note("craft_less", "undecided_probe=" + middle + "; retained_amount=" + selected.amount());
                markReduced(account);
                return true;
            } else high = middle - 1;
            if (tryEstimate && estimatedAmount >= low && estimatedAmount <= high) {
                middle = estimatedAmount;
                tryNeighbor = true;
            } else if (tryNeighbor && candidate.status().executable()) {
                middle = low;
                tryNeighbor = false;
            } else {
                middle = low + (high - low) / 2;
                tryNeighbor = false;
            }
            tryEstimate = false;
        }
        if (low <= high && !account.workRejected()) return false;
        // A probe proves that its quantity can be made. Exhausting the
        // binary search interval does not certify a globally maximal order
        // across alternatives, integer batches and startup requirements.
        markReduced(account);
        return true;
    }

    /** A captured attempt always decodes physical results against its own
     * original catalog. Only the full domain can discharge the stock question. */
    private final class CapturedAttempt implements PlanningScheduler.Cursor<GraphPlan<K>> {
        private final CapturedCatalog<K>.Work work;
        private final boolean full, original;

        CapturedAttempt(long count, PlanningBudget account, GraphMode mode, CatalystPolicy policy) {
            full = mode == GraphMode.FULL;
            original = count == amount;
            work = capturedCatalog.begin(target, count, available, emitable, recoverySeeds,
                    preserve, checkpoint == null && !directEmission, account)
                    .graphMode(mode).catalysts(policy).conditionalPreviews(true);
            if (expandAllocations) work.exploreRefillAllocations();
            if (full && !reuseAttempted) {
                reuseAttempted = true;
                work.reuseCandidate(reuseCandidate, localRebind, declarations);
                declarations = null;
                reuseCandidate = null;
            }
            work.forward(outcomes, full ? PlanChannel.Scope.EXACT : PlanChannel.Scope.SUBSET);
        }

        @Override public TaskTransition resume(PlanningScheduler.Slice slice) { return work.resume(slice); }
        @Override public CompletableFuture<?> waitingFor() { return work.waitingFor(); }
        @Override public GraphPlan<K> result() { return consume(work.result()); }
        @Override public GraphPlan<K> limited(PlanningBudget.Exhausted limit) { return consume(work.limited(limit)); }
        @Override public void close() { work.close(); }

        private GraphPlan<K> consume(CapturedCatalog.Result<K> result) {
            if (original && checkpoint == null && !directEmission) unavailableTarget = work.targetAbsent();
            if (full) {
                currentIncomplete = !result.plan().status().executable() && !result.coverage().complete()
                        && !work.originalProofComplete();
                if (original && !currentIncomplete) originalInventoryProof |= work.originalProofComplete();
            }
            return result.plan();
        }
    }

    private PlanningScheduler.Work<GraphPlan<K>> calculation(long count) {
        budget.note("request", "target=" + target + "; amount=" + count + "; strategy=" + strategy + "; preserve_seeds=" + preserve);
        currentIncomplete = boundedAlternatives || firstMode == GraphMode.ACYCLIC;
        if (firstMode == GraphMode.ACYCLIC) return acyclicCalculation(count, budget);
        CatalystPolicy policy = craftLess ? CatalystPolicy.MINIMAL : catalysts;
        if (capturedCatalog != null) return new CapturedAttempt(count, budget, GraphMode.FULL, policy);
        // Feasibility probes share the order budget and must not each repeat
        // the optional catalyst acceleration search.
        var trials = new CatalystPlanningWork<K>(policy, budget,
                selectedPolicy -> {
                    var work = new GraphPlanningWork<>(compiler, target, count, available, emitable,
                            recoverySeeds, preserve,
                            checkpoint == null && !directEmission, budget).requestTrial(selectedPolicy);
                    if (expandAllocations) work.exploreRefillAllocations();
                    // A rejection consumes the proposal only, never an ordinary
                    // search attempt or the remainder of craft-less probes.
                    if (!reuseAttempted) {
                        reuseAttempted = true;
                        work.reuseCandidate(reuseCandidate);
                        reuseCandidate = null;
                    }
                    return work;
                });
        trials.forward(outcomes, boundedAlternatives ? PlanChannel.Scope.SUBSET : PlanChannel.Scope.EXACT);
        return trials;
    }

    private long estimateAmount(GraphPlan<K> full) {
        java.math.BigInteger guess = java.math.BigInteger.valueOf(amount);
        for (var entry : full.initialExact().entrySet()) {
            if (emitable.contains(entry.getKey()) || entry.getValue().signum() == 0) continue;
            java.math.BigInteger scaled = java.math.BigInteger.valueOf(amount)
                    .multiply(PlanningInventory.exactAmount(available, entry.getKey()))
                    .divide(entry.getValue());
            guess = guess.min(scaled);
        }
        // A probe hint, never an upper-bound proof: batches, alternative
        // sources and startup costs need not scale with order quantity.
        return guess.max(java.math.BigInteger.ONE).longValueExact();
    }

    private void markReduced(PlanningBudget account) {
        if (!selected.status().executable() || selected.amount() == amount) return;
        // We have not proved this quantity maximal. The seed certificate for
        // the returned quantity is independent of the quantity bound.
        selected = selected.reportedInDomain(selected.status().partial(), account.nodes(), selected.planningNanos());
    }

    private boolean interruptedProbe(RuntimeException failure, PlanningBudget account) {
        if (completed || primaryFailure == failure || PlanRetention.inFlight(waitingFor())) throw failure;
        recordStop(account, PlanningStatus.Stop.FAILED);
        recover(failure, account);
        if (partialSearch) markReduced(account);
        return account == fallbackBudget ? acceptFallback(selected) : finish();
    }

    private GraphPlan<K> recover(RuntimeException failure, PlanningBudget account) {
        PlanRetention.checkSignal(failure);
        checkRequestCancellation();
        var paid = outcomes.retain(selected);
        if (!PlanRetention.usable(paid)) {
            if (latest().status().originalInfeasible()) throw provedFailure();
            throw failure;
        }
        PlanRetention.secondaryFailure(account, "result_transfer", failure);
        return selected = paid;
    }

    private RuntimeException provedFailure() {
        var proof = terminal(PlanningStatus.infeasible(), firstStop, PlanningStatus.Model.COMPLETE);
        recordFirst(proof);
        return primaryFailure = limitOrUnknown(proof);
    }

    private RuntimeException limitOrUnknown(PlanningStatus reason) {
        if (reason.stop().resourceLimit() && !reason.originalInfeasible())
            return new PlanningBudget.Exhausted(reason.stop(), budget.failureDetail());
        return new PlanningFailure(reason, budget.failureDetail());
    }

    private PlanningStatus failureReason() {
        var reason = selected.status();
        if (selectedIncomplete) {
            budget.failureDetail("input_alternatives_bounded; captured_result=" + reason +
                    "; omitted alternatives have not been disproved");
            reason = reason.in(PlanningStatus.Model.INCOMPLETE);
        }
        return terminal(reason, firstStop, scope());
    }

    private boolean finish() {
        checkRequestCancellation();
        selected = outcomes.retain(scopedPreview(selected, selectedIncomplete));
        if (latest().status().originalInfeasible() && !PlanRetention.usable(selected)) throw provedFailure();
        if (!selected.status().executable() && !selected.status().conditionalPreview() && (selected.missingExact().isEmpty() || selectedIncomplete && !fallbackMode)) {
            // Coverage applies before every negative exit, including a completed
            // child proof without a refill preview. Exhausted search and omitted
            // alternatives are separate reasons, not interchangeable budgets.
            PlanningStatus reason = failureReason();
            recordFirst(reason);
            if (!fallback(reason)) {
                primaryFailure = limitOrUnknown(reason);
                throw primaryFailure;
            }
            return completed;
        }
        if (selected.status().executable() && selectedIncomplete) {
            // A restricted positive witness is valid, but its seed/material
            // optimality cannot cover routes absent from the captured model.
            selected = selected.restrictedArchive();
        }
        if (originalInventoryProof && scope() == PlanningStatus.Model.COMPLETE && !latest().status().originalInfeasible()) outcomes.proveOriginal();
        if (selected.status().executable() && (fallbackBudget == null ? firstStop : secondStop) == null &&
                activeBudget().remainingCachePreparationTicks() >= PlanningBudget.Operation.SCAN.ticks) {
            // Offer the paid word now. Only deliver() can close the request:
            // a stop while preparing the index must still be observable.
            outcomes.select(selected);
            index = new JitIndexBuild<>(selected, activeBudget());
            return false;
        }
        return deliver();
    }

    /** The incumbent is settled. Subsequent visits can only fill its
     * fixed execution index, never re-enter a search or replace the answer. */
    private TaskTransition advanceIndex(PlanningScheduler.Slice slice) {
        try {
            if (slice != null && !slice.withBudget(activeBudget()).nextUncharged()) return TaskTransition.YIELDED;
            if (!index.step()) return TaskTransition.RUNNABLE;
        } catch (RuntimeException fault) {
            PlanRetention.secondaryFailure(activeBudget(), "execution_index", fault);
        }
        return TaskTransition.boundary(deliver());
    }

    private void releaseIndex() {
        if (index != null) index.close();
        index = null;
    }

    private boolean deliver() {
        releaseIndex();
        checkRequestCancellation();
        selected = outcomes.settle(selected, fallbackMode ? secondStop : firstStop, scope());
        recordFirst(selected.status());
        if (fallbackWork != null) {
            releaseFallbackWork();
            budget.phase(PlanningBudget.Phase.COMPLETE);
        }
        // Reporting and closing an attempt may themselves observe cancellation.
        // Historical evidence stays readable but is not permission to submit.
        checkRequestCancellation();
        delivery.returned();
        completed = true;
        return true;
    }

    /** The same primary algorithms receive a fresh, globally acyclic recipe domain. */
    private boolean fallback(PlanningStatus reason) {
        checkRequestCancellation();
        if (firstMode != GraphMode.FULL || !fallbackEnabled || fallbackAttempted) return false;
        if (reason.originalInfeasible() || !switch (reason.stop()) {
            case COMPLETED, TIMEOUT, SEARCH_LIMIT, MEMORY_LIMIT, GRAPH_LIMIT -> true;
            default -> false;
        }) return false;
        fallbackAttempted = true;
        // Stop siblings, release the old frontier, and restart only the model.
        // No spent work, timeout or internal cancellation is inherited.
        budget.stopAttempt();
        // A cut during rebind precedes creation of the main cursor. Its
        // reservations still count against the recovery attempt's pool.
        releaseSuffix();
        if (current != null) {
            current.close();
            current = null;
        }
        fallbackTrigger = reason;
        if (primaryFailure == null) primaryFailure = limitOrUnknown(reason);
        checkRequestCancellation();
        fallbackBudget = budget.reviewAttempt(cancelled);
        fallbackWork = acyclicCalculation(amount, fallbackBudget);
        budget.note("fallback", "mode=ACYCLIC; same_primary_limits; trigger=" + reason);
        // Public limited() remains synchronous for callers outside the
        // scheduler. Scheduled requests resume the identical state in advance.
        if (!advancing) while (!resume(null).finished()) { /* includes the post-settlement handoff */ }
        return true;
    }

    private void recordStop(PlanningBudget account, PlanningStatus.Stop stop) {
        if (stop == PlanningStatus.Stop.COMPLETED || stop == PlanningStatus.Stop.NONE) return;
        if (account == fallbackBudget) {
            if (secondStop == null) secondStop = stop;
        } else if (firstStop == null) firstStop = stop;
    }

    private PlanningScheduler.Work<GraphPlan<K>> acyclicCalculation(long count, PlanningBudget account) {
        if (capturedCatalog != null)
            return new CapturedAttempt(count, account, GraphMode.ACYCLIC, CatalystPolicy.MINIMAL);
        // The restricted domain has no cyclic catalysts to optimize. Keep
        // explicit final inventory requirements, without a seed-policy search.
        var work = new GraphPlanningWork<>(compiler, target, count, available, emitable, recoverySeeds,
                preserve, checkpoint == null && !directEmission, account, GraphMode.ACYCLIC);
        if (expandAllocations) work.exploreRefillAllocations();
        work.forward(outcomes, PlanChannel.Scope.SUBSET);
        return work;
    }

    private TaskTransition advanceFallback(PlanningScheduler.Slice slice) {
        try {
            GraphPlan<K> candidate;
            try (var timing = slice == null ? fallbackBudget.work(fallbackBudget.phase()) : null;
                 var costs = fallbackBudget.trace(PlanningCostTrace.Origin.FALLBACK, PlanningCostTrace.Stage.SEARCH)) {
                // The queue/admission owner stays the same, but both local
                // slicing and parallel children must charge the NEW account.
                var transition = fallbackWork.resume(slice == null ? null : slice.withBudget(fallbackBudget));
                if (!transition.finished()) return transition;
                candidate = fallbackWork.result();
                recordStop(fallbackBudget, candidate.status().stop());
            }
            candidate = scopedPreview(candidate, true);
            if (partialSearch || candidate.status().executable() || verifiedRefill(candidate, true)) {
                if (!consumeProbe(candidate, true, fallbackBudget)) {
                    var previous = fallbackWork;
                    fallbackWork = null;
                    previous.close();
                    fallbackWork = acyclicCalculation(middle, fallbackBudget);
                    return TaskTransition.YIELDED;
                }
                candidate = selected;
            }
            return TaskTransition.boundary(acceptFallback(candidate));
        } catch (RuntimeException failure) {
            try {
                var limit = PlanRetention.exhaustion(failure);
                if (limit != null && fallbackWork != null) return TaskTransition.boundary(fallbackLimited(limit));
                return TaskTransition.boundary(interruptedProbe(failure, fallbackBudget));
            } finally {
                if (!completed && index == null && fallbackWork != null) closeFallback();
            }
        } catch (Error error) {
            closeFallback();
            throw error;
        } finally {
            // Existing hosts observe the request's original account for UI
            // progress; publish the active phase without transferring its work.
            if (fallbackBudget != null) budget.phase(completed ? PlanningBudget.Phase.COMPLETE : fallbackBudget.phase());
        }
    }

    private boolean fallbackLimited(PlanningBudget.Exhausted limit) {
        secondStop = limit.limit();
        budget.note("fallback", "mode=ACYCLIC; trigger=" + fallbackTrigger + "; stopped=" + limit.limit() + "; work=" + fallbackBudget.nodes());
        try {
            var retained = retainedProbe(fallbackWork, limit, true);
            return acceptFallback(partialSearch ? PlanRetention.interrupted(selected, retained) : retained);
        } finally {
            // Harvesting an incumbent at the limit uses the same publication
            // lifetime as normal completion. Only abort an unsuccessful handoff.
            if (!completed) closeFallback();
        }
    }

    private boolean acceptFallback(GraphPlan<K> candidate) {
        checkRequestCancellation();
        secondResult = terminal(candidate == null ? PlanningStatus.unresolved(PlanningStatus.Model.RESTRICTED)
                : candidate.status(), secondStop, PlanningStatus.Model.RESTRICTED);
        candidate = outcomes.retain(candidate);
        if (candidate != null && (candidate.status().executable() || verifiedRefill(candidate, true))) {
            // A completed primary incumbent always wins over a failed second
            // attempt. Normally it already ended the request before this phase.
            if (selected == candidate || partialSearch || selected == null || !selected.status().executable() && !verifiedRefill(selected, selectedIncomplete)) {
                selected = candidate;
                selectedIncomplete = true;
                fallbackMode = true;
            }
            budget.note("fallback", "mode=ACYCLIC; cycle_solving=false; work=" + fallbackBudget.nodes() + "; result=" + selected.status());
            try {
                fallbackReporter.accept(new FallbackReport<>(target, amount, fallbackTrigger, secondResult,
                        fallbackBudget.nodes(), PlanRetention.reportedElapsed(fallbackBudget, budget)));
            } catch (RuntimeException fault) {
                PlanRetention.secondaryFailure(budget, "fallback_report", fault);
            }
            return finish();
        }
        budget.note("fallback", "mode=ACYCLIC; restricted_failure=" + (candidate == null ? "UNKNOWN" : candidate.status()));
        if (selected != null && (selected.status().executable() || verifiedRefill(selected, selectedIncomplete))) {
            return finish();
        }
        closeFallback();
        // A failed subset proves nothing about the original domain. Preserve
        // the full attempt's resource/unknown classification and diagnostic.
        throw primaryFailure;
    }

    private void closeFallback() {
        if (fallbackBudget != null) fallbackBudget.stopAttempt();
        releaseFallbackWork();
    }

    // A host may still need to validate a preview on its owner thread. Release
    // the frontier immediately, but retain the winning account until close().
    private void releaseFallbackWork() {
        var retiring = fallbackWork;
        fallbackWork = null;
        if (retiring != null) closeAttempt(retiring);
        if (fallbackBudget != null && secondReport == null) {
            var state = terminal(fallbackMode && selected != null ? selected.status() : secondResult,
                    secondStop, PlanningStatus.Model.RESTRICTED);
            secondReport = new AttemptReport(GraphMode.ACYCLIC, state,
                    fallbackBudget.lastObservedLimit(), PlanRetention.reportedElapsed(fallbackBudget, budget),
                    fallbackBudget.cachePreparationWork(), fallbackBudget.peakBytes());
        }
    }

    private void closeAttempt(PlanningScheduler.Work<?> retiring) {
        try {
            retiring.close();
        } catch (RuntimeException fault) {
            if (!(selected != null && latest().plan() == selected) &&
                    !(latest().status().originalInfeasible() && primaryFailure instanceof PlanningFailure failure && failure.status().originalInfeasible()))
                throw fault;
            PlanRetention.secondaryFailure(budget, "cleanup", fault);
        }
    }

    @Override
    public void close() {
        if (started) delivery.returned();
        if (!completed && latest().status().run() == PlanningStatus.Run.RUNNING) {
            var failure = PlanningFailure.status(primaryFailure);
            var reason = terminalSignal != null && !(terminalSignal instanceof CancellationException)
                    ? PlanningStatus.Stop.FAILED : terminalSignal != null || budget.explicitlyCancelled()
                    ? PlanningStatus.Stop.CANCELLED : failure == null ? PlanningStatus.Stop.CLOSED : failure.stop();
            // Closing the cursor is not a new solve. Preserve the last observed
            // plan, evidence and attempt, including a running partial delivery.
            var status = latest().status().withRun(reason);
            outcomes.finish(status);
            recordFirst(status);
        }
        if (firstReport == null) recordFirst(latest().status());
        closed = true;
        releaseIndex();
        scopeMatch = null;
        declarations = null;
        reuseCandidate = null;
        releaseSuffix();
        var retiring = current;
        current = null;
        try {
            if (retiring != null) closeAttempt(retiring);
        } finally {
            try {
                closeFallback();
            } finally {
                // The accounts share workspace. Only the scheduler may close it.
                var other = fallbackBudget;
                if (other != null && other.tracingAlgorithms()) other.traceAlgorithms().seal();
            }
        }
    }

    @Override
    public CompletableFuture<?> waitingFor() {
        if (index != null) return null;
        if (fallbackWork != null) return fallbackWork.waitingFor();
        return current == null ? null : current.waitingFor();
    }

    @Override
    public PlanningBudget activeBudget() {
        return fallbackBudget == null ? budget : fallbackBudget;
    }

    @Override
    public GraphPlan<K> result() {
        // selected also holds unpublished probes, including negative results
        // of restricted models. Only finish() can expose a scoped answer.
        return completed ? selected : null;
    }

    @Override
    public GraphPlan<K> limited(PlanningBudget.Exhausted limit) {
        if (completed) return selected;
        try {
            enter();
            return retainAtLimit(limit);
        } catch (RuntimeException | Error failure) {
            abortIfTerminal(failure);
            throw failure;
        }
    }

    private GraphPlan<K> retainAtLimit(PlanningBudget.Exhausted limit) {
        if (index != null) {
            recordStop(activeBudget(), limit.limit());
            deliver();
            return selected;
        }
        if (fallbackWork != null) {
            fallbackLimited(limit);
            return selected;
        }
        firstStop = limit.limit();
        selected = scopedPreview(selected, selectedIncomplete);
        if (current != null) {
            GraphPlan<K> retained = retainedProbe(current, limit, false);
            recordOrdinaryProof();
            if (partialSearch) {
                if (PlanRetention.interrupted(selected, retained) != selected) {
                    selected = retained;
                    selectedIncomplete = currentIncomplete;
                }
            } else if (retained.status().executable() && (selected == null || !selected.status().executable() || retained.amount() >= selected.amount())) {
                selected = retained;
                selectedIncomplete = currentIncomplete;
            } else if (verifiedRefill(retained, currentIncomplete) &&
                    (selected == null || !selected.status().executable() && selected.missingExact().isEmpty())) {
                selected = retained;
                selectedIncomplete = currentIncomplete;
            } else if ((retained.status().stop() == PlanningStatus.Stop.UNSUPPORTED_PATTERN_SEMANTICS ||
                    retained.status().stop() == PlanningStatus.Stop.QUEUE_LIMIT ||
                    retained.status().proof() == PlanningStatus.Proof.INFEASIBLE && !currentIncomplete) &&
                    (selected == null || !selected.status().executable() && selected.missingExact().isEmpty())) {
                // Switching domains cannot repair admission or unsupported physical semantics,
                // and restricted proofs cannot establish a full-domain failure.
                selected = retained;
                selectedIncomplete = false;
                finish();
                return selected;
            } else if (retained.status().proof() == PlanningStatus.Proof.INFEASIBLE && currentIncomplete &&
                    budget.failureDetail().startsWith("PROVEN_INFEASIBLE:")) {
                budget.failureDetail("RESTRICTED_PROOF_NOT_TRANSFERRED: preview stopped by " + limit.limit());
            }
        }
        selected = outcomes.retain(selected);
        if (selected == null || !selected.status().executable() && !verifiedRefill(selected, selectedIncomplete) &&
                (!partialSearch || selected.missingExact().isEmpty())) {
            if (latest().status().originalInfeasible()) throw provedFailure();
            primaryFailure = limit;
            var reason = PlanningStatus.stopped(limit.limit());
            recordFirst(reason);
            if (!fallback(firstReport.status())) throw limit;
            return selected;
        }
        if (partialSearch) {
            budget.note("craft_less", "limit=" + limit.limit() + "; retained_amount=" + selected.amount() + "; result=" + selected.status());
            markReduced(budget);
        }
        finish();
        return selected;
    }

    private boolean verifiedRefill(GraphPlan<K> plan, boolean incomplete) {
        return PlanRetention.preview(plan) && (!incomplete || plan.status().conditionalPreview());
    }

    /** A verified word from incomplete capture is still a valid conditional
     * bill. Missing producer alternatives remove necessity/optimality claims,
     * not its physical witness, and do not trigger a second solve. */
    private GraphPlan<K> retainedProbe(PlanningScheduler.Work<GraphPlan<K>> probe,
                                        PlanningBudget.Exhausted limit, boolean fallback) {
        try {
            // A lazy catalog establishes its coverage inside limited().
            var saved = probe.limited(limit);
            return scopedPreview(saved, fallback || currentIncomplete);
        } catch (RuntimeException stopped) {
            if (PlanRetention.inFlight(probe.waitingFor())) throw stopped;
            return recover(stopped, fallback ? fallbackBudget : budget);
        }
    }

    private GraphPlan<K> scopedPreview(GraphPlan<K> plan, boolean incomplete) {
        if (!incomplete || !PlanRetention.preview(plan)) return plan;
        if (budget.failureDetail().startsWith("PROVEN_INFEASIBLE:"))
            budget.failureDetail("RESTRICTED_PROOF_NOT_TRANSFERRED: bounded input alternatives");
        return plan.restrictedArchive();
    }
}
