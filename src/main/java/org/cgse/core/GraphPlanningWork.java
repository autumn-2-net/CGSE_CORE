// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.GraphProposalReview.Producer;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;

/** One order's retained search frontier, graph traversal, solve and final verification. */
public final class GraphPlanningWork<K> implements PlanningScheduler.Cursor<GraphPlan<K>> {

    private GraphCompiler<K> compiler;
    private final GraphCompiler<K> searchOwner;
    private GraphMode graphMode;
    private GraphDomainCompilation<K> domainCompilation;
    private boolean domainPrepared;
    private AcyclicFlowReview<K> flowReplay;
    private boolean coproductsTried;
    private GraphCoproducts<K> coproducts;
    private final K target;
    private final PlanChannel<K> outcomes;
    private ProgramPortfolio<K> programs;
    private boolean searchDone;

    /** Read the last admitted evidence without driving or finishing the search. */
    public PlanningSnapshot<K> latest() { return outcomes.latest(); }

    /** Observe this channel without retaining the mutable search or its resources. */
    public PlanningSnapshot.Source<K> updates() { return outcomes; }

    void forward(PlanChannel<K> owner, PlanChannel.Scope scope) {
        outcomes.forward(owner, scope);
    }

    private final long amount, started = System.nanoTime();
    private final Map<K, Long> stock;
    private final Map<K, Long> requiredSeeds;
    private final Set<K> external;
    private final boolean preserve, forceCraft;
    private final PlanningBudget budget;
    private final GraphSourceFrontier<K> sources;
    private Map<K, Integer> choices;
    private GraphCompilation<K> compiling;
    private GraphCompiler.Compiled<K> graph;
    private long graphMemory;
    private GraphSolve<K> solving;
    private GraphCompiler.Region<K> unresolvedRegion;
    private GraphStockViewPortfolio<K> stockView;
    private GraphOutputView<K> outputView;
    private boolean outputViewTried;
    private boolean stockViewTried, stockViewDelayed;
    private SearchDispatch dispatch;
    private GraphBootstrap<K> bootstrap;
    private PlanVerification<K> verifying;
    private GraphProposalReview<K> validation;
    private CatalystWaves<K> waves;
    private PlanningBudget.CandidateOrigin candidateOrigin = PlanningBudget.CandidateOrigin.SOURCE_GRAPH;
    private GraphPlan<K> productionVerified, alternativesVerified, supplyReceipt, retainedSupply, published;
    private GraphDeliveryReview<K> deliveryReview;
    private AllocationSearch<K> allocating;
    private IntegerCountSearch<K> countSearch;
    private boolean terminalLots;
    private OrderProofs<K> proofs;
    private CountOrderModel<K> orderModel;
    private boolean proofAttempted;
    private SourceExplanation<K> explaining;
    private OrderProofs<K>.SourceLookup sourceLookup, checkedChoices;
    private Map<K, Integer> sourceCore;
    private SeedPortfolio<K> seedOptimization;
    private boolean seedEntryApproved;
    private GraphPlan<K> positiveOptionsApproved;
    private boolean seedAttempted;
    private MissingStockAnalysis<K> missingAnalysis;
    private CountPayments<K> missingExpansion;
    private boolean refillBoundaryPending;
    private boolean deferRefillView;
    private RefillBoundaryDiagnostics.Pending<K> refillView;
    private RefillBoundaryDiagnostics<K> display;
    private RefillPreviewSelection.Display<K> selection;
    private long paidWitnessMemory;
    private CountPayments<K> positiveRefill, positiveRefillRetained;
    private GraphPlan<K> positiveRefillVerified, refillChoice;
    private GraphPlan<K> displacedSource;
    private RefillPublication<K> refillPublication;
    private enum EarlyPayment { UNREQUESTED, READY, RETIRED }
    private EarlyPayment earlyPayment = EarlyPayment.UNREQUESTED;
    private QuantityAnalysis<K> quantities;
    private SupplySchedule<K> activation;
    private AllocationSearch.Candidate<K> activationAssembly;
    private boolean quantityDeferred;
    private boolean missingPreview = true;
    private boolean expandAllocations;
    private Boolean quantityBlocked;
    private boolean needsMultipleSources;
    private Boolean stockBlocked;
    private boolean allocationAttempted, countAttempted;
    private boolean bootstrapTooLarge;
    private boolean triedTargetSeedConsumption;
    private GraphPlan<K> candidate, best, verified, result;
    private SeriesBatchAllocation<K> series;
    private GraphPlan<K> mandatoryShipment;
    private boolean balanceBeforeRouting;
    private RefillPublication<K> seriesBills;
    private BalanceTrial<K> balance;
    private CountSupplySearch<K> supplySearch;
    private long supplyBytes;
    private PlanVerification.Fold<K> supplyFold, sourceFold;
    private boolean supplyTried, tryStockFirst;
    private TerminalPriceProof<K> prices;
    private FirstSupply<K> firstSupply;
    private RefillWitnessCheck<K> sourceBill;
    private final CapturedBounds.Order<K> order;
    private GraphOpening<K> opening;
    private DisjointSupply<K> disjoint;
    private StockBackchain<K> backchain;
    private AllocationSearch.Candidate<K> stockAssembly;
    private long stockBytes;
    private boolean openingTried, meteredTried;
    private GraphPlan<K> terminalMinimum, jointMinimum;
    private GraphPlan<K> returnMinimum;
    private GraphPlan<K> preferredRotation;
    private RefillFrontier.Comparison<K> seriesComparison;
    private RefillPreviewSelection<K> previewSelection;
    /** The source's next operation. Independent proposals never overwrite
     * this cursor and have their own validation and feedback owners. */
    private enum SourceStep {
        SELECT("graph.select"), COMPILE("graph.compile"), FIRST_SUPPLY(FirstSupply.ID), SUPPORT(FirstSupply.ID),
        CYCLE("graph.cycle"), REGIONS("graph.regions"), PRICE("graph.price"),
        SERIES("graph.series"), RETURN_SERIES("graph.return_series"),
        BALANCE_ENTRY("graph.balance"), BALANCE_REPAIR("graph.balance"),
        STARTUP("graph.startup"), ALTERNATIVES("graph.source_alternatives"),
        ASSESS("graph.assess"), STOCK_CLOSURE("graph.stock_closure"), QUANTITIES(QuantityAnalysis.ID),
        VERIFY_BILL("graph.verify_bill"), CONFLICT("graph.conflict"), SEEDS("graph.seeds"),
        OUTPUT_VIEW("graph.output_view"), PAYMENTS("graph.payments"), PREVIEW("graph.preview"),
        COPRODUCTS(GraphCoproducts.ID), UNIT_FLOW(AcyclicUnitFlow.ID), DELIVER("graph.deliver");

        final String id;
        SourceStep(String id) { this.id = id; }
        boolean balancing() { return this == BALANCE_ENTRY || this == BALANCE_REPAIR; }
        boolean preparing() { return this == SELECT || this == COMPILE; }
    }

    private SourceStep sourceStep = SourceStep.SELECT;
    private int sourceAttempts;
    private CountProposals<K> countDemand;
    private boolean countDemandTried, cyclicStockTried;
    private CatalystPolicy catalystPolicy = CatalystPolicy.STOCK;
    private boolean requestTrial, independentSupply;
    private PlanReuseVerification<K> reuseVerification;
    private PlanReuseVerification.Race replayRace;
    private boolean startedWork;

    private void requireConfigurable() {
        if (startedWork || sourceStep != SourceStep.SELECT || published != null || !registeredSearch.get())
            throw new IllegalStateException("Planning already started");
    }
    private final java.util.concurrent.atomic.AtomicBoolean registeredSearch = new java.util.concurrent.atomic.AtomicBoolean();

    /**
     * Recheck one prior complete execution witness. The caller
     * must retain the actual program, not just counts; failed proposals never
     * become cached conclusions. Recipe bindings and current request obligations
     * are checked again, and an accepted plan carries no old optimality claim.
     */
    public GraphPlanningWork<K> reuseCandidate(GraphPlan<K> previous) {
        requireConfigurable();
        if (graphMode == GraphMode.ACYCLIC) return this;
        dropReplay();
        reuseVerification = previous == null || !budget.algorithmEnabled(PlanReuseVerification.ID) ? null :
                new PlanReuseVerification<>(previous, compiler, target, amount, stock, external, requiredSeeds,
                        preserve, forceCraft, budget, started, Set.of());
        return this;
    }

    void attachReplan(ReplanProposal<K> suffix) {
        if (reuseVerification != null) reuseVerification.attachReplan(suffix);
    }

    public GraphPlanningWork<K> catalysts(CatalystPolicy policy) {
        requireConfigurable();
        catalystPolicy = graphMode == GraphMode.ACYCLIC ? CatalystPolicy.MINIMAL : policy;
        return this;
    }

    /**
     * Continue beyond representative source changes and explore integer lot
     * splits and their combinations. Uses the same work and memory account.
     * The returned archive still makes no claim of global completeness.
     */
    public GraphPlanningWork<K> exploreRefillAllocations() {
        requireConfigurable();
        expandAllocations = true;
        return this;
    }

    /** The request coordinator varies only the catalyst policy between trials.
     * Public custom factories may vary other inputs, so they opt out by default. */
    GraphPlanningWork<K> requestTrial(CatalystPolicy policy) {
        catalysts(policy);
        requestTrial = true;
        return this;
    }

    boolean fixedTrial() { return requestTrial; }

    boolean sameRequest(GraphPlanningWork<K> other) {
        return graphMode == other.graphMode && amount == other.amount && preserve == other.preserve &&
                forceCraft == other.forceCraft && target.equals(other.target) &&
                external.equals(other.external) && requiredSeeds.equals(other.requiredSeeds);
    }

    boolean sameInventory(GraphPlanningWork<K> other) { return PlanningInventory.sameAmounts(stock, other.stock); }
    boolean sameCatalog(GraphPlanningWork<K> other) { return searchOwner == other.searchOwner; }

    boolean independentSupply() { return independentSupply && originalProofComplete(); }

    // Only the ordinary request coordinator guarantees a fixed model across
    // catalyst trials. A public custom factory can vary stock or recipes.
    private PlanningStatus.Stop stoppedBy;

    /** A restricted view owner may discard refill previews but still needs local proofs. */
    GraphPlanningWork<K> missingPreview(boolean enabled) {
        requireConfigurable();
        missingPreview = enabled;
        return this;
    }

    // A shortcut to existing pricing work. Never copied into the child's
    // own proof channel or into a changed request.
    private CapturedCatalog<K>.Work receiptOwner;

    /** The immutable owner of this exact child has proved a shortage
     * on the entire captured catalogue. A binding subset cannot restore stock.
     * Only route the child into billing. Keep the certificate with its owner. */
    void refineCapturedReceipt(CapturedCatalog<K>.Work owner) {
        requireConfigurable();
        if (missingPreview && completeDomain()) receiptOwner = owner;
    }

    // Closing stock rules out zero-purchase probes. A paid alternative
    // is a separate event and is needed before deferring invoice search.
    private boolean captureExcludesStock() {
        return receiptOwner != null && receiptOwner.excludesOriginal(this);
    }

    private boolean captureHasBill() {
        return receiptOwner != null && receiptOwner.hasFundedSupport(this);
    }

    GraphPlanningWork<K> deferRefillView() {
        deferRefillView = graphMode == GraphMode.FULL;
        return this;
    }

    RefillBoundaryDiagnostics.Pending<K> takeRefillView() {
        var pending = refillView;
        refillView = null;
        return pending;
    }

    public GraphPlanningWork(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                             boolean preserve, boolean forceCraft, PlanningBudget budget) {
        this(compiler, target, amount, stock, Set.of(), Map.of(), preserve, forceCraft, budget);
    }

    public GraphPlanningWork(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                             boolean preserve, boolean forceCraft, PlanningBudget budget) {
        this(compiler, target, amount, stock, external, Map.of(), preserve, forceCraft, budget);
    }

    public GraphPlanningWork(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                             Map<K, Long> requiredSeeds, boolean preserve, boolean forceCraft, PlanningBudget budget) {
        this(compiler, target, amount, stock, external, requiredSeeds, preserve, forceCraft, budget, compiler.mode());
    }

    public GraphPlanningWork(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Set<K> external,
                             Map<K, Long> requiredSeeds, boolean preserve, boolean forceCraft, PlanningBudget budget, GraphMode mode) {
        if (amount <= 0) throw new IllegalArgumentException("Non-positive order");
        this.compiler = requestedCompiler(compiler, mode);
        this.searchOwner = compiler;
        graphMode = mode;
        if (mode == GraphMode.ACYCLIC) catalystPolicy = CatalystPolicy.MINIMAL;
        domainPrepared = mode == compiler.mode();
        this.target = target;
        this.amount = amount;
        this.outcomes = new PlanChannel<>(amount, budget);
        outcomes.input(completeDomain() ? PlanningStatus.Model.COMPLETE : PlanningStatus.Model.RESTRICTED);
        this.stock = PlanningInventory.snapshot(stock);
        this.requiredSeeds = PlanningInventory.seeds(requiredSeeds);
        this.external = PlanningInventory.externalSnapshot(external, target);
        this.preserve = preserve;
        this.forceCraft = forceCraft;
        this.budget = budget;
        this.order = new CapturedBounds.Order<>(target, amount, this.stock, this.external, this.requiredSeeds, forceCraft);
        sources = new GraphSourceFrontier<>(order, budget);
        outcomes.capture(CapturedProof.Subject.fixed(compiler, order, preserve, mode, true));
        budget.note("source_search", "target=" + target + "; amount=" + amount + "; sources=" + compiler.producers(target).size());
        compiler.searchOpened();
        registeredSearch.set(true);
    }

    private static <K> GraphCompiler<K> requestedCompiler(GraphCompiler<K> compiler, GraphMode mode) {
        java.util.Objects.requireNonNull(mode);
        if (mode == GraphMode.FULL && compiler.mode() != GraphMode.FULL)
            throw new IllegalArgumentException("A restricted compiler cannot recover the FULL search model");
        return compiler;
    }

    PlanningBudget ownerBudget() { return budget; }

    @Override
    public TaskTransition resume(PlanningScheduler.Slice slice) {
        return resume(slice, false, true);
    }

    /** Synchronous callers drive the exact same retained state machine. */
    public boolean step() { return stepAdmitted(null); }

    // A catalog lends exactly one permit. Keep the slice for forks, but
    // never debit it twice for the same transition.
    boolean stepAdmitted(PlanningScheduler.Slice slice) {
        return resume(slice, true, false).finished();
    }

    /**
     * The catalog has no competing cursor and paid the first permit.
     * Nested strategies still owe their owner a handoff after one step.
     * Stop on a wave, a refused operation, or the end of this scheduler visit.
     */
    boolean continueAdmitted(PlanningScheduler.Slice slice) {
        var worker = budget.measuredWorker();
        return resume(slice, true, worker.turn == null && worker.request == null).finished();
    }

    private TaskTransition resume(PlanningScheduler.Slice slice, boolean borrowed, boolean batch) {
        boolean admitted = borrowed || slice == null;
        if (settled()) return TaskTransition.FINISHED;
        if (!registeredSearch.get()) throw new IllegalStateException("Closed graph planning work");
        try {
            if (!admitted && !slice.nextUncharged()) return TaskTransition.YIELDED;
            var origin = PlanningCostTrace.Origin.COORDINATOR;
            // Amortize one tracing scope over the permits of this visit.
            try (var costs = budget.trace(origin, PlanningCostTrace.Stage.OTHER)) {
                for (;;) {
                    try (var shared = proofs == null ? null : budget.retained(proofs)) {
                        if (step(slice, costs)) return TaskTransition.FINISHED;
                    }
                    // A borrowing caller only consumes the done bit. It will
                    // expose the wave itself if its outer task needs to park.
                    if (!batch || slice == null || borrowed && budget.workRejected()) return TaskTransition.YIELDED;
                    var pending = waitingFor();
                    if (pending != null) return TaskTransition.waiting(pending);
                    if (!slice.nextUncharged()) return TaskTransition.YIELDED;
                    if (costs != null) costs.select(origin, PlanningCostTrace.Stage.OTHER);
                }
            }
        } catch (PlanningBudget.Exhausted limit) {
            // An owner's own step may stop in a portfolio arm before drive()
            // is entered. Slice admission and child joins belong to the caller.
            if (!admitted || PlanningWave.inFlight(pendingWave())) throw limit;
            limited(limit);
            return TaskTransition.FINISHED;
        } catch (RuntimeException failure) {
            afterFailure(failure);
            return TaskTransition.FINISHED;
        }
    }

    // Do not resume a failed optional operation. Only an independently
    // approved word or a completed inventory proof can be recovered here.
    GraphPlan<K> afterFailure(RuntimeException failure) {
        PlanRetention.checkSignal(failure);
        budget.checkCancellation();
        if (PlanningWave.inFlight(pendingWave())) throw failure;
        var stop = PlanRetention.exhaustion(failure);
        if (stop != null) return limited(stop);
        var answer = published == null ? interrupted(PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE), failure) : published;
        if (!PlanRetention.conclusive(answer)) throw failure;
        PlanRetention.secondaryFailure(budget, "graph_refinement", failure);
        return answer;
    }

    private boolean settled() {
        if (published == null || result != published) return false;
        budget.checkCancellation();
        return true;
    }

    private boolean step(PlanningScheduler.Slice slice, PlanningCostTrace.Scope costs) {
        if (programs != null) {
            budget.checkCancellation();
            if (!programs.primary(slice, !searchDone)) return false;
        }
        if (!searchDone) {
            try (var turn = programs == null ? null : programs.searchTurn()) {
                searchDone = drive(slice, costs);
            }
            if (searchDone) {
                if (dispatch != null) dispatch.queue.finish();
                dropReplay();
            } else if (dispatch != null) dispatch.retireCompletedPayments();
            if (published != null && published == result) return true;
            if (completeDomain() && pendingWave() == null) {
                var paid = searchDone && PlanRetention.usable(result) ? result : latest().plan();
                if (paid != null && paid.amount() == amount && (programs != null || ProgramPortfolio.applicable(paid))) {
                    if (programs == null) programs = new ProgramPortfolio<>(budget, compiler, outcomes, stock, external,
                            requiredSeeds, forceCraft, catalystPolicy, started);
                    programs.observe(paid);
                    if (searchDone) selectArchive(publishDomainResult(paid), true);
                }
            }
            if (!searchDone || programs != null && !programs.idle()) return false;
        }
        // The physical portfolio has settled. A different primary in the
        // same archive must never enqueue a second round of optimization.
        boolean replaced = false;
        if (programs != null) {
            var paid = programs.deliver(result);
            if (paid == null) return false;
            if (paid != result) {
                result = approve(alternativesVerified = paid);
                replaced = true;
            }
        }
        if (selection == null && !replaced && missingPreview && PlanRetention.preview(result) &&
                (graphMode == GraphMode.FULL || compiler.verificationProducerIndexAvailable()) &&
                // An independently funded minimizer of the joint bill is
                // already a priced recommendation. Keep the entire archive,
                // but do not replace its leader by counting missing keys.
                !verifiedMinimum(jointMinimum, result) &&
                !result.alternatives().isEmpty() && alternativesApproved(result))
            selection = new RefillPreviewSelection.Display<>(result, compiler, stock, budget);
        if (selection != null) {
            if (!selection.step()) return false;
            selectDisplay();
        }
        // Completion precedes any later result(), limited() or slice admission.
        result();
        return true;
    }

    private boolean drive(PlanningScheduler.Slice slice, PlanningCostTrace.Scope costs) {
        startedWork = true;
        if (reuseVerification != null && domainPrepared && result == null && pendingWave() == null) {
            if (replayRace == null && !reuseVerification.expanded()) {
                try (var scope = budget.algorithm(PlanReuseVerification.ID)) { return stepReuseVerification(); }
            }
            var current = latest().plan();
            if (originalProofComplete() || current != null && current.status().executable()) dropReplay();
            else {
                if (replayRace == null) replayRace = new PlanReuseVerification.Race(budget, this::dropReplay);
                return replayRace.step(this::stepReuseVerification, () -> driveSearch(slice, costs));
            }
        }
        return driveSearch(slice, costs);
    }

    private boolean driveSearch(PlanningScheduler.Slice slice, PlanningCostTrace.Scope costs) {
        String failureBeforeStep = budget.failureDetail();
        try {
            // The optional annotation owns its cancellation/time check and
            // preserves the completed refill's failure detail on timeout.
            if (display == null && !(sourceStep == SourceStep.PAYMENTS && missingExpansion.diagnosing())) budget.relay();
            // Prepare the recipe domain before any reuse, count model, allocation or refill path.
            if (!domainPrepared) {
                try (var phase = budget.algorithm(SourceStep.COMPILE.id)) { stepDomainPreparation(); }
                return false;
            }
            if (result != null) return finishResult();
            return dispatch(slice, costs);
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() == PlanningStatus.Stop.MEMORY_LIMIT && reviewing(Producer.STOCK_SUPPLY)) {
                finishObservation(PlanningBudget.CandidateOutcome.INCONCLUSIVE);
                closeStockSupply();
                budget.failureDetail(failureBeforeStep);
                return false;
            }
            if (limit.limit() == PlanningStatus.Stop.MEMORY_LIMIT && validation != null && stockView != null) {
                // The parked stock frontier competes for space even when a
                // different producer delivered the proposal. Retire it once.
                // Replace a failed iterator, retaining only an exact paid fold.
                validation.releaseForRetry(false);
                retireStockFrontier();
                budget.failureDetail(failureBeforeStep);
                validation.restartReplay(this::verifyWithAssembly);
                return false;
            }
            result = limited(limit);
        } catch (ArithmeticException overflow) {
            finishObservation(PlanningBudget.CandidateOutcome.INCONCLUSIVE);
            budget.failureDetail("arithmetic: " + overflow + " at " + (overflow.getStackTrace().length == 0 ? "unknown" : overflow.getStackTrace()[0]));
            result = interrupted(PlanningStatus.stopped(PlanningStatus.Stop.AMOUNT_LIMIT));
        } catch (IllegalArgumentException invalid) {
            finishObservation(PlanningBudget.CandidateOutcome.INVALID);
            throw invalid;
        }
        return result != null;
    }

    /** The source cursor owns its control flow. Its siblings have their own
     * search states and borrow the current worker for one resumable step.
     * No elapsed service from another cursor can expire a parked search. */
    private boolean dispatch(PlanningScheduler.Slice slice, PlanningCostTrace.Scope costs) {
        if (preparation != null) {
            if (!preparation.isDone()) return false;
            var finished = preparation;
            preparation = null;
            try {
                finished.join();
            } finally {
                if (quantities != null && quantities.paired()) {
                    quantities.collect();
                    quantityAdvanced = true;
                }
            }
            // Only drain services that actually ran. A private payment
            // wave returns to normal competition with the graph cursors.
            boolean countVisit = countAdvanced, quantityVisit = quantityAdvanced;
            countAdvanced = quantityAdvanced = false;
            if (countReturned) {
                countReturned = false;
                if (quantityVisit && quantities.completed() && quantities.blocked()) blockInventory();
                return completeCountTurn();
            }
            if (quantityVisit) {
                needsMultipleSources = quantities.needsMultipleSources();
                if (quantities.completed()) return stepQuantityBounds();
                activation = quantities.takeProposal();
            }
            if (countVisit) exchangeCounts();
        }
        // Finished partitions must transfer their service and failures
        // before another candidate can replace the owner's control flow.
        if (disjoint != null && !disjoint.drain()) return false;
        // A child may publish an exact proof before its final owner visit.
        // Drain that handoff before testing whether stock search is blocked.
        if (countSearch != null && (countSearch.pendingWave() != null || countSearch.confirmedInfeasible())) {
            if (dispatch == null) dispatch = new SearchDispatch();
            // Only the mandatory handoff bypasses SearchDispatch.next().
            // Regular count turns already own a running integer ticket.
            long before = budget.turnTicks();
            try (var stage = budget.algorithm(Service.COUNTS.id)) {
                if (costs != null) costs.select(Service.COUNTS.origin, PlanningCostTrace.Stage.SEARCH);
                return dispatch.counts(slice);
            } finally {
                dispatch.account(Service.COUNTS, before);
            }
        }
        if (validation != null) {
            try (var stage = budget.algorithm("graph.verify_proposal")) {
                return verifyCandidate(costs);
            }
        }
        // A verified stock word already answers the feasibility question.
        // Finish its optional comparisons without relaunching competing
        // feasibility work. A paid preview keeps those competitors alive.
        if (waves != null || sourceStep == SourceStep.DELIVER || sourceStep == SourceStep.VERIFY_BILL ||
                sourceStep == SourceStep.COPRODUCTS && coproducts.base().status().executable() ||
                sourceStep == SourceStep.STARTUP && candidate.status().executable())
            return stepSource(slice, costs);
        boolean pricing = earlyPayment == EarlyPayment.READY && positiveRefillVerified == null;
        // The capture may have proved a shortage since this support opened.
        // Park its stock-only turns while pricing, without importing a claim
        // into the child's evidence or skipping any completed join above.
        boolean refining = sourceStep == SourceStep.SEEDS || inventoryBlocked() || pricingDomain() && captureHasBill();
        boolean funding = supplySearch != null && sourceStep.balancing();
        if (refining && !pricing && !funding) return stepSource(slice, costs);
        boolean waitingStock = stockViewDelayed || stockView != null;
        // A paid word proves delivery on extra inputs, not impossibility on
        // current stock. A surviving supply cursor can also outlive the
        // balancing pass with no such word. Give the shared quantity proof
        // its ordinary ticket in both cases, without changing the source cursor.
        if (!refining && pricingDomain() && !waitingStock &&
                canStartQuantity() && !countAttempted &&
                (balance == null || PlanRetention.preview(latest().plan()) ||
                        catalystPolicy.maxExtraCopies() == 0 && !balance.checking())) {
            beginQuantity(compiler);
            quantityDeferred = true;
        }
        if (countSearch == null && countDemand == null && allocating == null && !waitingStock &&
                !quantityDeferred && !sources.scouting() && !stockSupplyActive() &&
                !funding && !pricing)
            return stepSource(slice, costs);
        if (dispatch == null) dispatch = new SearchDispatch();
        return dispatch.next(slice, costs, waitingStock, funding, pricing, refining);
    }

    private boolean stepSource(PlanningScheduler.Slice slice, PlanningCostTrace.Scope costs) {
        if (costs != null) costs.select(costOrigin(),
                sourceStep.preparing() ? PlanningCostTrace.Stage.PREPARE : PlanningCostTrace.Stage.SEARCH);
        try (var stage = budget.algorithm(sourceStep.id);
             var owner = stockView == null ? null : budget.retained(stockView)) {
            return stepSourceOperation(slice);
        }
    }

    /** Independent competitors. SourceStep is a continuation of just SOURCE. */
    private enum Service {
        SOURCE("graph.source", PlanningCostTrace.Origin.SOURCE_GRAPH),
        SCOUT(GraphSourceFrontier.SCOUT, PlanningCostTrace.Origin.SOURCE_GRAPH),
        STOCK_SUPPLY("graph.stock_supply", PlanningCostTrace.Origin.ALLOCATION),
        COUNTS("graph.counts", PlanningCostTrace.Origin.INTEGER_COUNTS),
        PROJECTION("graph.count_proposals", PlanningCostTrace.Origin.INTEGER_COUNTS),
        ALLOCATION("graph.allocation", PlanningCostTrace.Origin.ALLOCATION),
        STOCK_VIEW("graph.stock_view", PlanningCostTrace.Origin.STOCK_VIEW),
        QUANTITY(QuantityAnalysis.ID, PlanningCostTrace.Origin.COORDINATOR),
        FUNDING("graph.terminal_prices", PlanningCostTrace.Origin.INTEGER_COUNTS),
        RECEIPT("graph.positive_refill", PlanningCostTrace.Origin.COORDINATOR),
        EXCHANGE("graph.receipt_exchange", PlanningCostTrace.Origin.INTEGER_COUNTS);

        final String id;
        final PlanningCostTrace.Origin origin;

        Service(String id, PlanningCostTrace.Origin origin) {
            this.id = id;
            this.origin = origin;
        }
    }

    private PlanningWave preparation;
    private boolean countAdvanced, countReturned, quantityAdvanced;

    private final class SearchDispatch implements PlanningBudget.Reclaimable {
        // The proposal rows and their demand workspace are speculative. Only
        // retire a parked, empty proposal on a failed mandatory reservation,
        // after reclaiming caches and checkpoints. Neither a failed attempt nor
        // eviction excludes a recipe from the full model.
        @Override public void trim(long bytes, PlanningBudget.Pressure level) {
            if (level == PlanningBudget.Pressure.RETIRE && countDemand != null && countDemand.result() == null) {
                countDemand.close();
                countDemand = null;
            }
        }

        private final AnytimeQueue queue = new AnytimeQueue(budget);
        private final java.util.EnumMap<Service, AnytimeQueue.Ticket> tasks = new java.util.EnumMap<>(Service.class);

        SearchDispatch() {
            for (var service : Service.values()) {
                var ticket = service == Service.SOURCE ? queue.add(service, service.id) : queue.dormant(service, service.id);
                if (ticket != null) tasks.put(service, ticket);
            }
        }

        private void ready(Service service, boolean active) {
            var ticket = tasks.get(service);
            if (ticket != null) ticket.ready(active);
            else if (active) throw new IllegalStateException("Disabled service started: " + service.id);
        }

        void account(Service service, long before) {
            tasks.get(service).account(budget.turnTicks() - before);
        }

        // These two cursors can be opened only once. Settle the active turn
        // before removing its ticket. A retained invoice or a prefix handed
        // to mandatory expansion no longer waits for optional service.
        void retireCompletedPayments() {
            if (supplyTried && supplySearch == null) retire(Service.FUNDING);
            if (earlyPayment == EarlyPayment.RETIRED || positiveRefillVerified != null) retire(Service.RECEIPT);
        }

        private void retire(Service service) {
            var ticket = tasks.remove(service);
            if (ticket != null) ticket.finish();
        }

        private boolean startCountsForQuantity() {
            return !countAttempted && (quantities.readyForHeavyAnalysis() ||
                    sourceStep.balancing() && quantities.eliminating() &&
                            (balance == null || balance.preferCounts() || balance.delayedOrder())) &&
                    (catalystPolicy.maxExtraCopies() == 0 || candidate == null || candidate.seeds().isEmpty());
        }

        // The owner handles all state transitions between services. Workers
        // advance only private cursors over the same immutable order. Never
        // park a sibling for reclamation or share a proof export journal.
        private boolean independent(AnytimeQueue.Ticket ticket) {
            return switch ((Service) ticket.key()) {
                case SOURCE -> sourceStep == SourceStep.REGIONS && solving != null ||
                        sourceStep.balancing() && balance != null && balance.canPrepare() &&
                        (quantityDeferred || countAttempted || !balance.preferCounts());
                case FUNDING -> positiveRefillVerified == null && supplySearch.canPrepare();
                case COUNTS -> countSearch.singleLane() && paymentExchange == null &&
                        (stockView == null || !stockView.sharesOrderProofs(proofs));
                case QUANTITY -> activation == null && !startCountsForQuantity();
                case STOCK_VIEW -> stockView != null && (countSearch == null || !stockView.sharesOrderProofs(proofs));
                case PROJECTION -> true;
                // The prefix walk and witness verifier are private. The DFS
                // reads live order conflicts and must stay with their owner.
                case ALLOCATION -> !allocating.readyForCountSearch();
                default -> false;
            };
        }

        private boolean prepare(PlanningScheduler.Slice slice) {
            if (slice == null || slice.parallelism() == 1 || budget.proofJournal() != null ||
                    captureExcludesStock()) return false;
            preparation = queue.stream(slice, outcomes, this::independent, this::advance,
                    quantities != null && quantities.eliminating() ? this::request : null);
            return preparation != null;
        }

        private AlgorithmRequests.Handle<?> request(AnytimeQueue.Ticket ticket) {
            if (ticket.key() != Service.QUANTITY) return null;
            return quantities.requestBounds();
        }

        private void advance(AnytimeQueue.Ticket ticket, PlanningWave.Exchange exchange) {
            switch ((Service) ticket.key()) {
                case SOURCE -> {
                    try (var stage = budget.algorithm(sourceStep.id)) {
                        if (sourceStep == SourceStep.REGIONS) {
                            prepareProposal(ticket, exchange, solving::step);
                        } else {
                            balance.prepare(exchange);
                            exchange.stopRenewals();
                            if (!balance.canPrepare()) {
                                ticket.returnToOwner();
                                exchange.requestOwner();
                            }
                        }
                    }
                }
                case STOCK_VIEW -> prepareProposal(ticket, exchange, stockView::step);
                case PROJECTION -> prepareProposal(ticket, exchange, countDemand::step);
                case ALLOCATION -> prepareProposal(ticket, exchange,
                        () -> allocating.step() || allocating.readyForCountSearch());
                case FUNDING -> {
                    supplySearch.prepare(exchange);
                    if (!supplySearch.canPrepare()) {
                        ticket.returnToOwner();
                        exchange.requestOwner();
                    }
                }
                case COUNTS -> {
                    countAdvanced = true;
                    if (stockView != null) countSearch.considerExecutionScout();
                    do {
                        countReturned = countSearch.step();
                    } while (!countReturned && !exchange.changed() && countSearch.singleLane() && budget.continueTurn());
                    if (countReturned) exchange.requestOwner();
                    // The owner imports new conflicts and releases split branches.
                    exchange.stopRenewals();
                }
                case QUANTITY -> {
                    quantityAdvanced = true;
                    if (quantities.paired()) {
                        do {
                            if (quantities.reduce()) {
                                exchange.requestOwner();
                                break;
                            }
                        } while (!exchange.changed() && budget.continueTurn());
                        break;
                    }
                    do {
                        if (quantities.step()) {
                            if (quantities.blocked()) exchange.requestOwner();
                            break;
                        }
                    } while (!exchange.changed() && !quantities.readyToShare() && budget.continueTurn());
                    if (quantities.completed() || quantities.readyToShare() || quantities.eliminating())
                        exchange.stopRenewals();
                }
                default -> throw new IllegalStateException("Unexpected preparation peer");
            }
        }

        // These cursors retain their terminal answer. Only the owner can
        // consume it, install the next service or release its workspace.
        private void prepareProposal(AnytimeQueue.Ticket ticket, PlanningWave.Exchange exchange,
                                     java.util.function.BooleanSupplier step) {
            do {
                if (step.getAsBoolean()) {
                    ticket.returnToOwner();
                    exchange.requestOwner();
                    break;
                }
            } while (!exchange.changed() && budget.continueTurn());
        }

        boolean next(PlanningScheduler.Slice slice, PlanningCostTrace.Scope costs, boolean waitingStock, boolean paying,
                     boolean pricing, boolean refining) {
            // No path through a final negative handoff may strand a live
            // alternative. A completed positive check is published immediately.
            boolean terminal = sourceStep == SourceStep.ASSESS || sourceStep == SourceStep.SELECT &&
                    sourceLookup == null && sources.empty() &&
                    (allocationAttempted || best == null || singleSourceBill(best));
            // Only the balance trial needs the source cursor at this gate.
            // A surviving quote keeps its ticket even after stock is ruled out.
            ready(Service.SOURCE, (refining || !terminal) && (!paying || balance != null));
            ready(Service.RECEIPT, pricing);
            ready(Service.SCOUT, !refining && sources.scouting());
            ready(Service.STOCK_SUPPLY, !refining && stockSupplyActive() && graph != null);
            ready(Service.FUNDING, paying);
            ready(Service.COUNTS, !refining && countSearch != null);
            ready(Service.EXCHANGE, !refining && paymentExchange != null);
            ready(Service.PROJECTION, !refining && countDemand != null);
            ready(Service.ALLOCATION, !refining && allocating != null);
            ready(Service.STOCK_VIEW, !refining && waitingStock);
            ready(Service.QUANTITY, !refining && quantityDeferred);
            // The selected component cannot run until its opening quote
            // returns. Give that dependency the initial count preference
            // only while it is the sole remaining gate on the first bill.
            boolean firstPrice = missingPreview && paying && balance == null && sourceStep == SourceStep.BALANCE_ENTRY && latest().plan() == null;
            // Terminal only retires SOURCE. The independent stock, quantity
            // and allocation cursors may still have an entire search to run.
            if (!refining && prepare(slice)) return false;
            var chosen = queue.select();
            if (chosen == null) return stepSource(slice, costs);
            var service = (Service) chosen.key();
            try (var turn = chosen.begin();
                 var parked = countDemand == null || service == Service.PROJECTION ? null : budget.retained(this)) {
                if (costs != null && service != Service.SOURCE)
                    costs.select(service.origin, PlanningCostTrace.Stage.SEARCH);
                switch (service) {
                    case SOURCE -> { return stepSource(slice, costs); }
                    case SCOUT -> {
                        if (sources.advanceScout() && !countAttempted && !inventoryBlocked()) startCountSearch();
                    }
                    case STOCK_SUPPLY -> {
                        stepStockSupply(slice);
                        if (reviewing(Producer.STOCK_SUPPLY)) turn.progress();
                    }
                    case COUNTS -> { return counts(slice); }
                    case PROJECTION -> stepCountDemand();
                    case ALLOCATION -> { return stepAllocationTurn(); }
                    case STOCK_VIEW -> {
                        if (stockView == null && !startStockView()) { stockViewDelayed = false; return false; }
                        stepStockView();
                    }
                    case QUANTITY -> {
                        // Elimination competes with an already productive balance
                        // search. Open a second count model on a stalled balance
                        // or when propagation actually reaches exact analysis.
                        if (startCountsForQuantity()) startCountSearch();
                        return stepQuantityBounds();
                    }
                    case FUNDING -> {
                        if (firstPrice) turn.focus();
                        stepSupplySearch();
                    }
                    case RECEIPT -> stepPositiveRefill();
                    case EXCHANGE -> { return stepExchange(); }
                }
                return result != null && finishResult();
            }
        }

        boolean counts(PlanningScheduler.Slice slice) {
            if (stockView != null) countSearch.considerExecutionScout();
            return stepCountTurn(slice);
        }
    }

    private boolean selectSourceBranch() {
        if (sourceLookup != null) return beginSourceCompilation();
        if (bootstrapTooLarge && !countAttempted) {
            budget.note("source_dispatch", "bootstrap_range_limit; trying_exact_counts");
            startCountSearch();
            return false;
        }
        if (forceCraft && !external.contains(target) &&
                compiler.producers(target).isEmpty()) {
            // No admitted recipe can manufacture the target. A shopping
            // list for it is a diagnostic only. Expanding final reserves
            // from that list could spend output that was never produced.
            budget.checkpoint();
            budget.note("target", "no_pattern; forced production unavailable; requested=" + amount);
            result = failure(PlanningStatus.unresolved(outcomes.latest().status().model()));
            return finishResult();
        }
        if (!allocationAttempted && best != null && !singleSourceBill(best)) {
            scoutAllocation();
            if (sources.empty()) return false;
        }
        if (sources.empty()) {
            if (best == null || best.missingExact().isEmpty()) {
                budget.failureDetail(compiler.producers(target).isEmpty() && forceCraft ?
                        "NO_TARGET_PATTERN: " + target : "NO_EXECUTABLE_WITNESS: source_choices=" + sources.visited());
                result = failure(PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE));
                return finishResult();
            }
            if (stockBlocked == null) missingAnalysis = new MissingStockAnalysis<>(compiler, target, stock, external,
                    requiredSeeds.keySet(), Set.of(), forceCraft, budget);
            sourceStep = SourceStep.ASSESS;
            return false;
        }
        choices = sources.select(compiler);
        if (choices == null) return false;
        // Source explanations were checked with all unmentioned
        // choices free. Reusing one does not require rebuilding the
        // same rejected dependency graph first.
        if (proofs != null && best != null) sourceLookup = proofs.sourceLookup(choices, null);
        return beginSourceCompilation();
    }

    private boolean readSourceCore() {
        if (sourceLookup != null && !sourceLookup.step()) return false;
        sourceCore = sourceLookup == null ? null : sourceLookup.result();
        sourceLookup = null;
        return true;
    }

    private boolean beginSourceCompilation() {
        var checked = sourceLookup;
        if (!readSourceCore()) return false;
        if (sourceCore != null) {
            prepareAlternatives();
            budget.note("source_backjump", "before_compile; relevant_decisions=" + sourceCore.size());
            return false;
        }
        budget.release(graphMemory);
        graphMemory = 0;
        graph = null;
        checkedChoices = checked;
        compiling = new GraphCompilation<>(compiler, target, requiredSeeds.keySet(), choices, Set.of(), external, forceCraft, budget);
        sourceStep = SourceStep.COMPILE;
        return result != null && finishResult();
    }

    private boolean compileSourceBranch(PlanningScheduler.Slice slice) {
        if (compiling != null) {
            // The outer coordinator admitted this operation. A
            // second slice gate can starve compilation at quantum 1.
            if (!compiling.step(slice)) return false;
            graph = compiling.result();
            compiling.close();
            compiling = null;
            long bytes = graph.estimatedBytes();
            budget.reserve(bytes);
            graphMemory = bytes;
            if (proofs != null) sourceLookup = proofs.sourceLookup(choices, graph.selected().keySet(), checkedChoices);
            checkedChoices = null;
        }
        if (!readSourceCore()) return false;
        if (sourceCore != null && best != null) {
            prepareAlternatives();
            return false;
        }
        if (sourceAttempts == 0 && firstSupply == null && graphMode == GraphMode.FULL &&
                forceCraft && external.isEmpty() && requiredSeeds.isEmpty() &&
                compiler.catalog() == compiler.verificationCatalog()) {
            if (budget.algorithmEnabled(Service.STOCK_SUPPLY.id) && graph.recipes().size() == 1) {
                disjoint = DisjointSupply.begin(compiler.producers(target), target, amount, stock, budget);
                if (disjoint != null) disjoint.checkScope(compiler);
            } else if (budget.algorithmEnabled(Service.STOCK_SUPPLY.id) && !stock.isEmpty() &&
                    graph.regions().stream().anyMatch(GraphCompiler.Region::cyclic))
                backchain = new StockBackchain<>(compiler, target, amount, stock, catalystPolicy, budget);
            return checkFirstSupply();
        }
        return dispatchSource();
    }

    private boolean checkFirstSupply() {
        if (!choices.isEmpty() || !budget.algorithmEnabled(SourceStep.FIRST_SUPPLY.id)) return dispatchSource();
        // Try a first-use cut before ranking a wide family of alternatives.
        firstSupply = FirstSupply.begin(compiler, target, stock, graph, budget);
        if (firstSupply == null) return dispatchSource();
        sourceStep = SourceStep.FIRST_SUPPLY;
        return false;
    }

    private boolean stockSupplyActive() {
        return disjoint != null || backchain != null || stockAssembly != null;
    }

    // This optional stock-only strategy owns neither the source cursor
    // nor the priced opening. A proposal borrows the common verifier and
    // returns the interrupted source unchanged on rejection.
    private void stepStockSupply(PlanningScheduler.Slice slice) {
        String previous = budget.failureDetail();
        try {
            if (!tryStockSupply(slice)) return;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
            budget.failureDetail(previous);
            closeStockSupply();
            return;
        }
        if (disjoint != null && disjoint.exhaustedStock()) {
            budget.checkCancellation();
            closeStockSupply();
            blockInventory();
            budget.note("stock_boundary", "all physical suppliers exhaust exclusive raw inputs");
            beginMissingPreview();
            return;
        }
        if (stockAssembly == null || stockAssembly.plan == null || !stockAssembly.plan.status().executable()) {
            closeStockSupply();
            return;
        }
        review(Producer.STOCK_SUPPLY, stockAssembly.plan, PlanningBudget.CandidateOrigin.ALLOCATION);
    }

    private boolean tryStockSupply(PlanningScheduler.Slice slice) {
        if (stockAssembly == null && backchain != null) {
            if (!backchain.step()) return false;
            if (!backchain.funded()) return true;
            stockAssembly = new AllocationSearch.Candidate<>(backchain.steps(), backchain.recipes(),
                    target, amount, stock, requiredSeeds, external, preserve, forceCraft, false, budget, started, graphMode)
                    .startupCatalog(compiler.verificationCatalog(), Set.of());
        }
        if (stockAssembly == null) {
            if (!disjoint.step(slice)) return false;
            if (disjoint.exhaustedStock()) return true;
            var selection = disjoint.selection();
            disjoint.close();
            disjoint = null;
            if (selection.isEmpty()) return true;
            long bytes = 512L + 256L * selection.size();
            if (!budget.tryReserveSpare(bytes)) return true;
            stockBytes = bytes;
            var steps = new ArrayList<PlanStep>(selection.size());
            var selected = new LinkedHashMap<String, GraphRecipe<K>>();
            for (var recipe : selection) {
                budget.charge(1);
                steps.add(new PlanStep.Batch(recipe.id(), 1));
                selected.put(recipe.id(), recipe);
            }
            stockAssembly = new AllocationSearch.Candidate<>(new PlanStep.Sequence(steps), selected,
                    target, amount, stock, requiredSeeds, external, preserve, forceCraft, false, budget, started, graphMode)
                    .startupCatalog(compiler.verificationCatalog(), Set.of());
        }
        return stockAssembly.step();
    }

    private void dropSupply() {
        if (firstSupply != null) firstSupply.close();
        firstSupply = null;
    }

    private boolean selectSupply() {
        if (!firstSupply.step()) return false;
        if (!firstSupply.applicable()) dropSupply();
        else {
            if (firstSupply.blocked()) {
                blockInventory();
                budget.note("stock_boundary", "mandatory producer blocked");
                if (!missingPreview) {
                    beginMissingPreview();
                    return false;
                }
            }
            if (firstSupply.ordinal > 0) {
                var next = Map.of(firstSupply.key, firstSupply.ordinal);
                if (sources.prefer(next)) {
                    sourceStep = SourceStep.SELECT;
                    return false;
                }
                dropSupply();
            }
        }
        return dispatchSource();
    }

    private boolean dispatchSource() {
        // Proven conflicts skipped above are not source attempts.
        sourceAttempts++;
        triedTargetSeedConsumption = false;
        budget.note("compile", "choice=" + sources.visited() + "; recipes=" + graph.recipes().size() + "; regions=" + graph.regions().size() +
                "; cyclic=" + graph.regions().stream().filter(GraphCompiler.Region::cyclic).count());
        // A feedback component with competing sources can spend
        // most of its first pass trying to repair one bad mix.
        // Project all suppliers before committing to that mix.
        if (firstSupply == null && graphMode == GraphMode.FULL && sourceAttempts == 1 &&
                graph.regions().stream().anyMatch(GraphCompiler.Region::cyclic)) {
            sourceStep = SourceStep.CYCLE;
            if (startOpening() || beginOpening(GraphOpening.Query.FIRST)) return false;
            return startCycle();
        }
        solveRegions();
        return result != null && finishResult();
    }

    private boolean startCycle() {
        if (!meteredTried) {
            meteredTried = true;
            if (beginOpening(GraphOpening.Query.METERED)) return false;
        }
        if (budget.algorithmEnabled(SourceStep.RETURN_SERIES.id) &&
                graph.recipes().values().stream().anyMatch(this::returnCandidate)) {
            series = new SeriesBatchAllocation<>(compiler, target, amount, stock, requiredSeeds,
                    external, forceCraft, preserve, budget, started);
            sourceStep = SourceStep.RETURN_SERIES;
            return false;
        }
        if (startCoupledCounts()) return false;
        solveRegions();
        return result != null && finishResult();
    }

    // Admit a cheap terminal receipt before the larger frontier starts.
    // Reuse a paid fold when the local binding and inventory checks are
    // smaller than a catalog scan. A first-use cut can also close a unit bill.
    private boolean earlyBill() {
        if (!missingPreview || positiveRefillVerified != null || sourceAttempts != 1 ||
                !completeDomain() || !PlanRetention.preview(candidate) ||
                !candidate.alternatives().isEmpty()) return false;
        if (firstSupply != null) {
            if (firstSupply.blocked() || !PlanRetention.unitBill(candidate)) return false;
        } else {
            long checks = (long) graph.recipes().size() + graph.selected().size() +
                    candidate.initialExact().size() + candidate.missingExact().size();
            if (compiler.catalog().size() <= checks) return false;
        }
        // Reject an obvious intermediate before reserving scratch. The
        // resumable verifier must still check every outstanding material.
        return compiler.producers(candidate.missingExact().keySet().iterator().next()).isEmpty();
    }

    private boolean solveSourceBranch() {
        if (waves != null && solving == null) {
            if (!waves.step()) return false;
            if (waves.useful()) {
                graph = waves.graph();
                solveRegions();
                solving.regroup(waves);
            } else {
                releaseWaves();
                beginVerification(candidateOrigin);
            }
            return false;
        }
        if (!solving.step()) return false;
        candidate = offered(solving.result());
        releaseSourceFold();
        boolean forced = solving.forcedInputs() && graphMode == GraphMode.FULL &&
                sourceAttempts == 1 && forceCraft && requiredSeeds.isEmpty() && choices.isEmpty() &&
                compiler.catalog() == compiler.verificationCatalog();
        // Retain only for the immediate handoff. Alternative and refill
        // searches need their entire workspace and can replace this word.
        if (candidate.status().executable() || forced && missingPreview) sourceFold = solving.retainAssembly();
        else if (waves == null && earlyBill()) {
            var fold = solving.retainAssembly();
            if (fold != null || firstSupply != null) {
                sourceBill = new RefillWitnessCheck<>(compiler, stock, external, requiredSeeds, Set.of(), forceCraft, budget);
                if (firstSupply != null) sourceBill.indexed(firstSupply.key, firstSupply.ordinal);
                if (fold != null) sourceBill.fromAssembly(candidate, fold);
            }
        }
        unresolvedRegion = solving.unresolvedRegion();
        candidateOrigin = PlanningBudget.CandidateOrigin.SOURCE_GRAPH;
        budget.note("region_solve", candidate.status() + "; missing_keys=" + candidate.missingExact().size());
        solving.close();
        solving = null;
        if (waves != null) {
            if (!candidate.status().executable() && !candidate.missingExact().isEmpty()) startBootstrap();
            sourceStep = SourceStep.STARTUP;
            return false;
        }
        if (forced) {
            budget.note("quantity", "forced single-output DAG; minimum terminal bill");
            terminalMinimum = candidate;
            blockInventory();
            beginMissingPreview();
            return false;
        }
        if (firstSupply != null) {
            if (!candidate.status().executable() && firstSupply.blocked()) {
                dropSupply();
                // Original stock was ruled out. One purchased terminal unit
                // attains both integer lower bounds after physical verification.
                if (missingPreview && PlanRetention.unitBill(candidate) &&
                        compiler.producers(candidate.missingExact().keySet().iterator().next()).isEmpty())
                    terminalMinimum = candidate;
                beginMissingPreview();
                return false;
            }
            if (sourceBill == null) dropSupply();
        }
        if (graphMode == GraphMode.FULL && sourceAttempts == 1 &&
                !candidate.missingExact().isEmpty() &&
                graph.regions().stream().anyMatch(GraphCompiler.Region::cyclic) &&
                candidate.missingExact().keySet().stream().allMatch(k -> {
                    var sources = compiler.producers(k);
                    return sources.isEmpty() || RecipeCountModel.change(sources.get(0), k) <= 0;
                }))
            prices = new TerminalPriceProof<>(compiler, candidate, stock, requiredSeeds, external, budget);
        sourceStep = SourceStep.PRICE;
        return result != null && finishResult();
    }

    private void closeStockSupply() {
        if (disjoint != null) { disjoint.close(); disjoint = null; }
        if (backchain != null) { backchain.close(); backchain = null; }
        if (stockAssembly != null) { stockAssembly.close(); stockAssembly = null; }
        budget.release(stockBytes);
        stockBytes = 0;
    }

    private boolean beginOpening(GraphOpening.Query query) {
        opening = GraphOpening.begin(query, compiler, graph, order, preserve, missingPreview, started, budget);
        return opening != null;
    }

    private boolean startOpening() {
        if (openingTried) return false;
        openingTried = true;
        if (!beginOpening(GraphOpening.Query.PRICE)) return false;
        meteredTried = true;
        return true;
    }

    private boolean stepOpening() {
        boolean blocked = opening.stockExhausted();
        var state = opening.advance();
        if (!blocked && opening.stockExhausted()) blockInventory();
        if (state != TaskState.FINISHED) return false;
        var plan = opening.proposal();
        switch (opening.outcome()) {
            case PROPOSAL -> {
                // Keep the assembly alive through its independent replay.
                review(Producer.OPENING, plan, PlanningBudget.CandidateOrigin.ALLOCATION);
                return false;
            }
            case VERIFIED_PERIOD -> {
                if (plan.status().executable()) acceptCountPlan(plan, PlanningBudget.CandidateOrigin.ALLOCATION);
                else {
                    receiveShortage(plan, opening.assembly(), true);
                    candidate = returnMinimum = plan;
                    beginMissingPreview();
                }
            }
            case MINIMUM_DEBT -> {
                receiveShortage(plan, opening.assembly(), false);
                budget.note("quantity", "minimum terminal debt on physical prefixes");
                candidate = terminalMinimum = plan;
                beginMissingPreview();
            }
            case STOCK_BLOCKED -> beginMissingPreview();
            case FIRST_BLOCKED -> solveRegions();
            case NO_QUOTE -> { /* the source still has its own continuation */ }
        }
        closeOpening();
        return false;
    }

    private void closeOpening() {
        if (opening != null) opening.close();
        opening = null;
    }

    // A paid direct source missing a first-batch raw input cannot start
    // from stock. Give the next target binding first refusal before building
    // a whole-catalog balance. The bill remains live and the new binding
    // still gets the ordinary joint searches on failure.
    private void redirectUnfundedSource() {
        if (!forceCraft || firstSupply != null || stockSupplyActive() || graph.recipes().size() != 1 ||
                !choices.isEmpty() || !sources.empty() || compiler.producers(target).size() < 2 ||
                inventoryBlocked() || captureHasBill()) return;
        var key = candidate.missingExact().keySet().iterator().next();
        var recipe = graph.selected().get(target);
        if (recipe == null || external.contains(key) || !compiler.producers(key).isEmpty() ||
                recipe.inputs().getOrDefault(key, 0L) <= stock.getOrDefault(key, 0L)) return;
        sources.queueNext(target, true);
        if (!sources.empty()) {
            // The predecessor stays in seen. It never qualified for the
            // first stock attempt, so retain that admission for its sibling.
            sourceAttempts = 0;
            sourceStep = SourceStep.SELECT;
        }
    }

    private boolean checkSupport() {
        GraphCompiler<K> scope = null;
        if (canStartQuantity()) {
            if (!firstSupply.prepareSupport()) return false;
            scope = firstSupply.supportDomain();
        }
        if (scope == null) {
            dropSupply();
            sourceStep = SourceStep.PRICE;
        } else {
            beginQuantity(scope);
            sourceStep = SourceStep.QUANTITIES;
        }
        return false;
    }

    private boolean priceSourceBranch() {
        if (sourceBill != null) {
            if (!sourceBill.checkOpening(candidate)) return false;
            boolean accepted = sourceBill.accepted();
            sourceBill.reset();
            sourceBill = null;
            if (accepted) {
                if (firstSupply != null) {
                    firstSupply.afterOffer(candidate);
                    sourceStep = SourceStep.SUPPORT;
                }
                retainPositiveRefill(terminalBill(candidate));
                redirectUnfundedSource();
                return false;
            }
            dropSupply();
        }
        if (prices != null) {
            if (!prices.step()) return false;
            boolean minimum = prices.minimum();
            boolean returned = prices.returned();
            prices.close();
            prices = null;
            if (minimum) {
                budget.note("quantity", "terminal price bounds match bill");
                if (returned) returnMinimum = candidate;
                else terminalMinimum = candidate;
                blockInventory();
                beginMissingPreview();
                return false;
            }
        }
        if (graphMode == GraphMode.FULL && sourceAttempts == 1 &&
                !candidate.status().executable() &&
                graph.selected().keySet().stream().anyMatch(key -> compiler.producers(key).size() > 1) &&
                startOpening()) return false;
        if (sourceAttempts == 1 && !candidate.status().executable() &&
                graph.regions().stream().noneMatch(GraphCompiler.Region::cyclic) &&
                graph.selected().keySet().stream().anyMatch(key -> compiler.producers(key).size() > 1)) {
            if (budget.algorithmEnabled(SourceStep.SERIES.id)) {
                series = new SeriesBatchAllocation<>(compiler, target, amount, stock, requiredSeeds, external,
                        forceCraft, preserve, budget, started);
                if (missingPreview) series.allowBill();
                sourceStep = SourceStep.SERIES;
                return false;
            }
            if (startBalanceOrPricing(SourceStep.BALANCE_REPAIR)) return false;
        }
        if (sources.visited() >= 2 && budget.algorithmEnabled(SourceStep.CONFLICT.id) && !candidate.status().executable() &&
                graph.selected().keySet().stream().anyMatch(key -> compiler.producers(key).size() > 1)) {
            sourceStep = SourceStep.CONFLICT;
            return false;
        }
        afterSolve();
        return result != null && finishResult();
    }

    private void startBootstrap() {
        if (graphMode == GraphMode.FULL && budget.algorithmEnabled(GraphBootstrap.ID))
            bootstrap = new GraphBootstrap<>(compiler, graph, order, candidate, catalystPolicy, waves,
                    triedTargetSeedConsumption, budget, started);
    }

    private void closeBootstrap() {
        if (bootstrap != null) bootstrap.close();
        bootstrap = null;
    }

    private boolean stepBootstrapCandidate() {
        if (bootstrap != null) {
            if (bootstrap.advance() != TaskState.FINISHED) return false;
            bootstrapTooLarge |= bootstrap.outOfRange();
            paidWitnessMemory += bootstrap.takeCharge();
            if (candidate != bootstrap.result()) candidateOrigin = PlanningBudget.CandidateOrigin.BOOTSTRAP;
            candidate = offered(bootstrap.result());
            closeBootstrap();
        }
        if (waves != null && !increasesParallelism()) return acceptVerified();
        if (candidate.status().executable()) {
            beginVerification(candidateOrigin);
        } else {
            if (best == null || (!candidate.missingExact().isEmpty() &&
                    (best.missingExact().isEmpty() || candidate.missingExact().size() < best.missingExact().size())))
                best = candidate;
            if (retryWithTargetSeed()) return false;
            prepareAlternatives();
        }
        return result != null && finishResult();
    }

    private boolean verifyCandidate(PlanningCostTrace.Scope costs) {
        var checked = validation;
        if (costs != null) costs.select(PlanningCostTrace.Origin.valueOf(checked.origin.name()), PlanningCostTrace.Stage.VERIFY);
        // Only the actual proposing view receives the service and feedback.
        // An independent quantity activation can complete while views wait.
        var owner = reviewing(Producer.STOCK_VIEW) ? stockView : null;
        int view = owner == null ? -1 : owner.proposalView();
        long search = owner == null ? 0 : budget.threadSearchTicks();
        long service = owner == null ? 0 : budget.turnTicks();
        try (var parked = stockView != null && owner == null ? budget.retained(stockView) : null) {
            if (checked.advance() != TaskState.FINISHED) return false;
        } finally {
            if (owner != null) {
                owner.validationTicks(view, budget.threadSearchTicks() - search);
                if (dispatch != null) dispatch.account(Service.STOCK_VIEW, service);
            }
        }
        if (checked.reason() == ForceCraftProof.Outcome.MEMORY_LIMIT && stockView != null) {
            checked.releaseForRetry(true);
            retireStockFrontier();
            return false;
        }
        if (checked.feedback() != CandidateFeedback.ACCEPTED) return rejectCandidate(checked);

        candidate = approve(checked.plan);
        candidateOrigin = checked.origin;
        if (candidate != mandatoryShipment) mandatoryShipment = null;
        if (verifying != null) verifying.close();
        verifying = checked.takeReceipt();
        finishObservation(PlanningBudget.CandidateOutcome.ACCEPTED);
        if (owner != null) {
            owner.feedback(CandidateFeedback.ACCEPTED);
            stockView = null;
        }
        if (checked.producer == Producer.ACTIVATION) closeActivation();
        if (checked.producer == Producer.STOCK_SUPPLY || checked.producer == Producer.OPENING) {
            if (checked.producer == Producer.STOCK_SUPPLY) closeStockSupply();
            else closeOpening();
            if (startWaves(candidate)) {
                verifying.close();
                verifying = null;
                return false;
            }
        }
        // The debit floor belongs only to this exact approved word.
        // It skips a componentwise comparison, never a seed or proof pass.
        if (candidate != mandatoryShipment && startCoproducts(candidate)) return false;
        return refineShipment();
    }

    private boolean rejectCandidate(GraphProposalReview<K> checked) {
        var feedback = checked.feedback();
        budget.note("force_craft", "candidate_rejected; reason=" + checked.reason());
        finishObservation(feedback == CandidateFeedback.REJECTED ? PlanningBudget.CandidateOutcome.REJECTED :
                PlanningBudget.CandidateOutcome.INCONCLUSIVE);
        switch (checked.producer) {
            case STOCK_SUPPLY -> { closeStockSupply(); return false; }
            case STOCK_VIEW -> {
                if (stockView != null) stockView.feedback(feedback);
                return false;
            }
            case ACTIVATION -> { closeActivation(); return false; }
            case OPENING -> { closeOpening(); return false; }
            case SOURCE -> {
                if (waves != null) return acceptVerified();
                if (retryWithTargetSeed()) return false;
                // Reject the word, not a count vector or the entire model.
                if (best == null) best = new GraphPlan<>(target, amount, preserve, new PlanStep.Sequence(List.of()),
                        Map.of(), Map.of(), Map.of(), Map.of(), PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE), budget.nodes(), System.nanoTime() - started);
                prepareAlternatives();
                return false;
            }
        }
        throw new AssertionError(checked.producer);
    }

    private boolean refineShipment() {
        if (optimizeSeeds(candidate)) return false;
        return acceptVerified();
    }

    private void prepareAlternatives() {
        sources.prepare(graph, sourceCore, candidate, unresolvedRegion);
        sourceStep = SourceStep.ALTERNATIVES;
    }

    private boolean stepSourceAlternatives() {
        if (sources.advanceAlternatives() == TaskState.FINISHED) sourceStep = SourceStep.SELECT;
        return false;
    }

    private boolean stepAllocationTurn() {
        if (!allocating.step()) {
            // Compile and reuse nested programs before solving global
            // counts. A count witness may need enormous buffers where
            // the existing hierarchical program only needs one seed.
            if (!countAttempted && allocating.readyForCountSearch()) startCountSearch();
            return false;
        }
        GraphPlan<K> allocated = offered(allocating.result());
        allocating = null;
        if (allocated != null) {
            budget.note("allocation", "witness_found");
            beginVerifiedProposal(allocated, PlanningBudget.CandidateOrigin.ALLOCATION);
        } else {
            budget.note("allocation", "no_witness; continuing alternatives");
            if (!countAttempted) startCountSearch();
        }
        return result != null && finishResult();
    }

    private boolean assessShortage() {
        if (stockBlocked == null) {
            if (!missingAnalysis.step()) return false;
            stockBlocked = missingAnalysis.blocked();
            if (stockBlocked && completeDomain()) outcomes.proveOriginal();
            missingAnalysis.close();
            missingAnalysis = null;
        }
        // Source ordering and the number of alternatives do not prove a
        // shortage. If requested, verify this as a conditional word even
        // when the stock problem is unresolved.
        if (!missingPreview) {
            result = failure(inventoryBlocked() ? PlanningStatus.infeasible() : PlanningStatus.unresolved(PlanningStatus.Model.COMPLETE));
            return finishResult();
        }
        if (!inventoryBlocked())
            budget.failureDetail("UNPROVEN_MISSING: witness_needs=" + best.missingExact().size() + "; alternatives may still be feasible");
        // Prove the proposed missing-material preview really reaches
        // the goal when funded. It remains non-executable until its
        // exact deficits are supplied and a new request is planned.
        verifyMissing();
        return result != null && finishResult();
    }

    private boolean verifyShortage() {
        if (!verifying.step()) return false;
        boolean net = verifying.verifiedDelta(target).compareTo(BigInteger.valueOf(amount)) >= 0;
        if (net) best.markNetProductionVerified(verifying);
        // A request for final stock can use an opening balance. That does
        // not establish net manufacture for a later forced request.
        if (net || !needsProductionProof(best)) {
            approve(best);
            // This terminal bill is already funded and replayed. Optional
            // seed minimisation or source search can be interrupted before
            // ever calling back. Publish only the approved primary here.
            if (publishable(best)) outcomes.witness(best, completeDomain());
        }
        // A tight deficit still leaves the borrowed seed objective open.
        if (net && best != terminalMinimum && best != returnMinimum && startCoproducts(best)) return false;
        return refineShortage();
    }

    private boolean refineShortage() {
        if (optimizeSeeds(best)) return false;
        if (expandMissing(best)) return false;
        result = missingPreview ? terminalBill(best) : best;
        discardQuantityAnalysis();
        sourceStep = SourceStep.DELIVER;
        return result != null && finishResult();
    }

    private boolean assessMissingInputs() {
        if (!missingAnalysis.step()) return false;
        stockBlocked = missingAnalysis.blocked();
        if (stockBlocked && completeDomain()) outcomes.proveOriginal();
        missingAnalysis.close();
        missingAnalysis = null;
        afterSolve();
        return result != null && finishResult();
    }

    private void closeActivation() {
        if (activationAssembly != null) { activationAssembly.close(); activationAssembly = null; }
        if (activation != null) { activation.close(); activation = null; }
    }

    private boolean stepActivation() {
        try {
            if (activationAssembly == null) {
                if (!activation.step()) return false;
                if (!activation.funded()) { closeActivation(); return false; }
                activationAssembly = new AllocationSearch.Candidate<>(activation.steps(), activation.bindings(), target, amount,
                        stock, requiredSeeds, external, preserve, forceCraft, false, budget, started, graphMode)
                        .startupCatalog(compiler.mode() == GraphMode.FULL ? compiler.verificationCatalog() : compiler.catalog(), Set.of());
            }
            if (!activationAssembly.step()) return false;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
            closeActivation();
            return false;
        }
        if (activationAssembly.plan == null) { closeActivation(); return false; }
        budget.note("quantity", "activated_sources; count=" + activationAssembly.plan.recipes().size());
        // A quantity witness belongs to that analysis. Its rejection says
        // nothing about a parked stock view or the current source selection.
        review(Producer.ACTIVATION, activationAssembly.plan, PlanningBudget.CandidateOrigin.ALLOCATION);
        return false;
    }

    private boolean pricingDomain() {
        return sourceStep.balancing() && (supplySearch != null || balance != null);
    }

    // A zero-credit proof must not discard the live shared-terminal
    // allocation or the positive-credit variables on the same inventory.
    private boolean pendingPrice() {
        return missingPreview && (pricingDomain() || sourceStep == SourceStep.SERIES && series != null);
    }

    private boolean canStartQuantity() {
        return quantities == null && quantityBlocked == null && !captureExcludesStock() &&
                budget.algorithmEnabled(Service.QUANTITY.id);
    }

    private void beginQuantity(GraphCompiler<K> scope) {
        quantities = new QuantityAnalysis<>(scope, target, amount, stock, external, requiredSeeds, Set.of(), budget, forceCraft);
    }

    private boolean stepQuantityBounds() {
        if (sourceStep == SourceStep.QUANTITIES && firstSupply != null) {
            // Every omitted alternative failed a necessary first-use test.
            // A negative closes stock and attains the verified unit bill.
            // An inconclusive reduced query cannot suppress the full domain.
            if (!quantities.step()) return false;
            var minimum = quantities.blocked() ? firstSupply.receipt() : null;
            quantities = null;
            dropSupply();
            if (minimum != null) {
                blockInventory();
                budget.note("stock_boundary", "closed support");
                terminalMinimum = minimum;
                beginMissingPreview();
            } else sourceStep = SourceStep.PRICE;
            return false;
        }
        if (activation != null) return stepActivation();
        if (!quantityDeferred && quantities.readyToShare()) {
            quantityDeferred = true;
            budget.note("quantity", "bounds_inconclusive; deferred_exact_analysis");
            afterSolve();
            return false;
        }
        boolean done = quantities.step();
        needsMultipleSources = quantities.needsMultipleSources();
        if (!done) {
            activation = quantities.takeProposal();
            return false;
        }
        if (quantities.blocked()) blockInventory();
        else if (quantityBlocked == null) quantityBlocked = false;
        budget.note("quantity", "proven_blocked=" + quantityBlocked);
        quantities = null;
        boolean deferred = quantityDeferred;
        quantityDeferred = false;
        if (quantityBlocked) {
            if (pendingPrice()) return false;
            beginMissingPreview();
        }
        else if (!deferred) afterSolve();
        return result != null && finishResult();
    }

    private CountPaymentExchange<K> paymentExchange;
    private boolean paymentOffered;

    private boolean exchangeable(GraphPlan<K> incumbent) {
        var head = latest().plan();
        return PlanRetention.preview(incumbent) && PlanRetention.sameWitness(head, incumbent) &&
                incumbent.alternatives().isEmpty() && head.alternatives().isEmpty() &&
                incumbent.refillOptimality() == null && head.refillOptimality() == null;
    }

    private boolean stepExchange() {
        if (!paymentExchange.step(compiler, stock, requiredSeeds, external, Set.of(), forceCraft, started)) return false;
        var plan = paymentExchange.result;
        if (plan != null && positiveRefillVerified == paymentExchange.receipt &&
                exchangeable(paymentExchange.receipt)) {
            paidWitnessMemory += paymentExchange.takeCharge();
            retainPositiveRefill(plan.status().executable() ? plan : terminalBill(plan));
            // A second paid witness cannot replace the first on its own.
            // The original physical check and strict box improvement authorize it.
            if (!plan.status().executable()) improvePrimary(positiveRefillVerified);
        }
        closeExchange();
        return result != null && finishResult();
    }

    private void closeExchange() {
        if (paymentExchange != null) {
            paymentExchange.close();
            paymentExchange = null;
        }
    }

    private boolean stepCountTurn(PlanningScheduler.Slice slice) {
        if (!countSearch.step(slice)) {
            exchangeCounts();
            return false;
        }
        return completeCountTurn();
    }

    private void exchangeCounts() {
        if (!paymentOffered && missingPreview && graphMode == GraphMode.FULL &&
                budget.algorithmEnabled(Service.EXCHANGE.id) &&
                countSearch.pendingWave() == null && exchangeable(positiveRefillVerified)) {
            paymentExchange = countSearch.exchange(positiveRefillVerified);
            paymentOffered = paymentExchange != null;
        }
    }

    private boolean completeCountTurn() {
        // The exchange uses this search's immutable model. Its frontier
        // cannot outlive the count owner or delay a terminal handoff.
        closeExchange();
        if (countSearch.terminalLimit() != null) {
            result = limited(countSearch.terminalLimit());
            return true;
        }
        GraphPlan<K> counted = offered(countSearch.result());
        boolean proved = countSearch.infeasible();
        budget.note("integer_counts", "witness=" + (counted != null) + "; proven_infeasible=" + proved);
        countSearch = null;
        // An unfinished stock equation has no payment columns. The
        // other cursor already owns independent credit variables.
        if (balance != null && (counted != null || proved && (!missingPreview ||
                supplySearch != null && balance.solvingStock()))) {
            balance.close();
            balance = null;
        }
        if (counted != null) {
            if (allocating != null) allocating.discard();
            allocating = null;
            acceptCountPlan(counted, PlanningBudget.CandidateOrigin.INTEGER_COUNTS);
        } else if (proved) {
            // This proof concerns every allowed source and the
            // captured inventory. UI preview availability cannot
            // send an already closed order back into source search.
            blockInventory();
            // Closing the zero-credit domain says nothing about either
            // price cursor. Their current lower bounds and trial vectors
            // remain valid under precisely the same inventory.
            if (pendingPrice()) return false;
            if (best != null && !best.missingExact().isEmpty()) candidate = best;
            beginMissingPreview();
        } else if (balance == null && !allocationAttempted) {
            scoutAllocation();
        }
        return result != null && finishResult();
    }

    private boolean stepConflict() {
        if (explaining == null) {
            if (!ensureProofs()) return false;
            if (proofs == null || proofs.model == null) {
                afterSolve();
                return result != null && finishResult();
            }
            explaining = new SourceExplanation<>(proofs, compiler, target, requiredSeeds.keySet(), Set.of(), graph, choices, budget);
            if (budget.yieldRequested()) return false;
        }
        if (!explaining.step()) return false;
        sourceCore = explaining.result();
        if (proofs.rootBlocked()) blockInventory();
        explaining.close();
        explaining = null;
        afterSolve();
        return result != null && finishResult();
    }

    private boolean stepSourceOperation(PlanningScheduler.Slice slice) {
        switch (sourceStep) {
            case SELECT -> { return selectSourceBranch(); }
            case COMPILE -> { return compileSourceBranch(slice); }
            case FIRST_SUPPLY -> { return selectSupply(); }
            case SUPPORT -> { return checkSupport(); }
            case REGIONS -> { return solveSourceBranch(); }
            case PRICE -> { return opening == null ? priceSourceBranch() : stepOpening(); }
            case STARTUP -> { return stepBootstrapCandidate(); }
            case ALTERNATIVES -> { return stepSourceAlternatives(); }
            case ASSESS -> { return assessShortage(); }
            case VERIFY_BILL -> { return verifyShortage(); }
            case STOCK_CLOSURE -> { return assessMissingInputs(); }
            case QUANTITIES -> { return stepQuantityBounds(); }
            case CONFLICT -> { return stepConflict(); }
            case SEEDS -> { if (!stepSeedOptimization()) return false; }
            case OUTPUT_VIEW -> { if (!stepOutputView()) return false; }
            case PAYMENTS -> { if (!stepMissingExpansion(slice)) return false; }
            case PREVIEW -> selectMissingPreview();
            case COPRODUCTS -> { return advanceCoproducts(); }
            case UNIT_FLOW -> stepFlowReplay();
            case SERIES, RETURN_SERIES -> stepSeries();
            case CYCLE -> { return opening == null ? startCycle() : stepOpening(); }
            case BALANCE_ENTRY, BALANCE_REPAIR -> stepBalance();
            case DELIVER -> {
                if (result == null) throw new IllegalStateException("Delivery without a selected result");
            }
        }
        return result != null && finishResult();
    }

    private void dropReplay() {
        if (reuseVerification != null) reuseVerification.close();
        reuseVerification = null;
        if (replayRace != null) replayRace.finish();
        replayRace = null;
    }

    private boolean stepReuseVerification() {
        budget.relay();
        if (!reuseVerification.step()) return false;
        var reused = reuseVerification.result();
        dropReplay();
        if (reused == null) return false;
        budget.attribute(reused, PlanReuseVerification.ID);
        result = approve(reused);
        budget.phase(PlanningBudget.Phase.COMPLETE);
        sourceStep = SourceStep.DELIVER;
        return true;
    }

    private void stepDomainPreparation() {
        if (domainCompilation == null) domainCompilation = compiler.beginDomain(target, amount, stock, external, requiredSeeds, forceCraft, graphMode, budget);
        if (!domainCompilation.step()) return;
        compiler = domainCompilation.result();
        // Its retained domain/index reservation lives until this solve closes.
        domainPrepared = true;
        var hint = domainCompilation.unitFlowHint();
        if (hint == null || !missingPreview && !hint.missing().isEmpty()) return;
        // Only the filtered concrete catalog may supply the physical bindings.
        // Counts are already in transfer order. Ordinary assembly still derives
        // the prefix, actual shortfall and target obligation independently.
        try {
            flowReplay = new AcyclicFlowReview<>(hint, compiler, order, preserve, budget, started);
            sourceStep = SourceStep.UNIT_FLOW;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
            discardFlowReplay();
        }
    }

    // A balanced execution can be payable before the selected cycle has
    // priced parallel startup copies. Publish that execution immediately.
    // Reuse the region and bootstrap passes for one optional improvement,
    // with no shortage search or new source frontier on the incumbent.
    private void acceptCountPlan(GraphPlan<K> plan, PlanningBudget.CandidateOrigin origin) {
        candidate = approve(plan);
        candidateOrigin = origin;
        if (startWaves(plan)) return;
        beginVerification(origin);
    }

    private boolean startWaves(GraphPlan<K> plan) {
        if (graph != null && graphMode == GraphMode.FULL && preserve && amount > 1 && catalystPolicy.parallelism() > 1 &&
                !plan.initialExact().isEmpty()) {
            // A verified peer can win during an ordinary region or
            // bootstrap. Neither cursor describes this witness's waves.
            if (solving != null) { solving.close(); solving = null; }
            closeBootstrap();
            waves = new CatalystWaves<>(graph, compiler, plan, stock, external, catalystPolicy, budget);
            sourceStep = SourceStep.REGIONS;
            return true;
        }
        return false;
    }

    private void releaseWaves() {
        if (waves != null) waves.close();
        waves = null;
    }

    private boolean increasesParallelism() {
        if (!candidate.status().executable()) return false;
        for (var seed : verified.seeds().entrySet()) {
            budget.charge(1);
            if (candidate.seeds().getOrDefault(seed.getKey(), 0L) < seed.getValue()) return false;
        }
        for (var seed : candidate.seeds().entrySet()) {
            budget.charge(1);
            var used = verified.initialExact().get(seed.getKey());
            if (used == null) continue;
            if (used.compareTo(BigInteger.valueOf(seed.getValue())) <= 0 &&
                    seed.getValue() > verified.seeds().getOrDefault(seed.getKey(), 0L)) return true;
            // Extra copies of a returned tool are working stock. They allow
            // wider dispatch without increasing the mandatory return floor.
            // A larger serial prefix alone is not evidence of parallelism.
            if (sourceFold != null && sourceFold.word() == candidate.steps() &&
                    verified.seeds().containsKey(seed.getKey())) {
                var opening = candidate.initialExact().getOrDefault(seed.getKey(), BigInteger.ZERO);
                var flow = sourceFold.summary();
                if (opening.compareTo(used) > 0 && opening.compareTo(flow.required(seed.getKey())) > 0 &&
                        flow.delta(seed.getKey()).signum() >= 0) return true;
            }
        }
        return false;
    }

    private boolean acceptVerified() {
        releaseWaves();
        result = verified;
        discardQuantityAnalysis();
        budget.phase(PlanningBudget.Phase.COMPLETE);
        sourceStep = SourceStep.DELIVER;
        return finishResult();
    }

    private void solveRegions() {
        // A cyclic first selection may spend its entire visit in one
        // component. Let stock-backed competitors advance on the same
        // queue before that selection has produced a missing-input bill.
        if (graphMode == GraphMode.FULL && sourceAttempts == 1 && !stock.isEmpty() && !inventoryBlocked() &&
                graph.regions().stream().anyMatch(GraphCompiler.Region::cyclic) &&
                graph.selected().keySet().stream().anyMatch(key -> compiler.producers(key).size() > 1))
            requestStockView();
        solving = GraphSolve.selected(compiler, graph, order, stock, preserve, catalystPolicy, false, budget, started);
        sourceStep = SourceStep.REGIONS;
    }

    private boolean returnCandidate(GraphRecipe<K> recipe) {
        if (recipe.inputs().size() != 1 || recipe.outputs().size() != 2) return false;
        budget.compilationCharge(1);
        var inputs = compiler.producers(recipe.inputs().keySet().iterator().next());
        if (inputs.size() != 1) return false;
        var source = inputs.get(0);
        return source.inputs().size() == 1 && source.outputs().size() == 1 &&
                recipe.outputs().containsKey(source.inputs().keySet().iterator().next());
    }

    private boolean startCoupledCounts() {
        // A selection composed of unary transfers can close a cycle even
        // when the complete domain has an independent way to feed it.
        boolean unitCoProducts = !graph.recipes().values().stream().allMatch(r -> r.outputs().size() == 1)
                && graph.recipes().values().stream().noneMatch(r -> r.outputs().size() > 1 &&
                        r.outputs().values().stream().anyMatch(n -> n > 1));
        if (unitCoProducts) {
            // A unit return can hide the only recycle route behind a
            // competing, separately produced input. A second copy of the
            // same co-production, or a returned tool with no net gain,
            // gives no reason to delay the first regional schedule.
            for (K key : graph.selected().keySet()) {
                var alternatives = compiler.producers(key);
                if (alternatives.size() < 2) continue;
                int available = 0;
                boolean separate = false;
                for (var recipe : alternatives) {
                    budget.compilationCharge(1);
                    if (RecipeCountModel.change(recipe, key) <= 0) continue;
                    separate |= recipe.outputs().size() == 1;
                    if (++available > 1 && separate) {
                        return startBalanceOrPricing(SourceStep.BALANCE_ENTRY);
                    }
                }
            }
            return false;
        }
        return graph.selected().keySet().stream().anyMatch(k -> compiler.producers(k).size() > 1) &&
                startBalanceOrPricing(SourceStep.BALANCE_ENTRY);
    }

    private boolean startBalanceOrPricing(SourceStep step) {
        if (graphMode != GraphMode.FULL || !forceCraft || !requiredSeeds.isEmpty()) return false;
        // The zero-credit and positive-credit relaxations own separate cursors.
        // A short direct route can close the request while pricing is still live.
        if (budget.algorithmEnabled(step.id))
            balance = new BalanceTrial<>(compiler, target, amount, stock, external, preserve, missingPreview, budget, started);
        if (!captureHasBill() && !supplyTried && !external.contains(target) && budget.algorithmEnabled(Service.FUNDING.id)) {
            supplyTried = true;
            supplySearch = new CountSupplySearch<>(compiler, target, amount, stock, external, preserve, budget, started);
            if (receiptOwner != null) supplySearch.excludeCornerWhen(caps -> receiptOwner.excludesCorner(this, caps));
            supplySearch.preferStockWhen(() -> positiveRefillVerified != null && !inventoryBlocked());
        }
        if (balance == null && supplySearch == null) return false;
        // A joint lot repair can request a receipt on its own debit event.
        // Without that handoff the regional shortage already qualifies for
        // the ordinary payment turn. Keep it live alongside the new search.
        if (step == SourceStep.BALANCE_REPAIR && (balance == null || sourceStep != SourceStep.SERIES) &&
                !captureExcludesStock()) requestSourcePayment();
        sourceStep = step;
        return true;
    }

    // Only the unrestricted root balance search owns this slot. The original
    // inventory proof and the checked terminal words are independent events.
    // Transfer the complete receipt, including a challenger whose physical
    // replay has finished but whose relative rank may still be pending.
    private GraphPlan<K> takeSupplyResult() {
        var proposal = offered(supplySearch.result());
        if (supplySearch.blocked() && (proposal == null || !proposal.status().executable())) blockInventory();
        if (proposal != null && (proposal.status().executable() || missingPreview)) {
            if (supplySearch.checkedOptions(proposal)) supplyReceipt = proposal;
            supplyBytes += supplySearch.takeCharge();
            supplyFold = supplySearch.fold();
        }
        supplySearch.close();
        supplySearch = null;
        return proposal;
    }

    // The competing balance search finished or the owner was interrupted.
    // Do not drop the paid words when another route has already published one.
    private void collectSupplyResult() {
        var proposal = takeSupplyResult();
        if (proposal == null || verified != null && verified.status().executable()) return;
        if (proposal.status().executable()) approve(proposal);
        else if (missingPreview) {
            var bill = terminalBill(proposal);
            if (inventoryBlocked()) {
                retainVerifiedSupply(bill);
                if (verified == null) approve(bill);
            } else retainConditionalSupply(bill);
        }
    }

    private void retainConditionalSupply(GraphPlan<K> bill) {
        if (positiveRefillVerified == null) retainPositiveRefill(bill);
        else {
            var offered = publishDomainResult(bill);
            if (alternativesApproved(bill)) supplyReceipt = offered;
            retainVerifiedSupply(offered);
        }
    }

    private void retainVerifiedSupply(GraphPlan<K> bill) {
        if (!PlanRetention.preview(bill) || !bill.netProductionVerified()) return;
        if (refillChoice != null && !refillChoice.alternatives().isEmpty() && !alternativesApproved(refillChoice)) return;
        if (!bill.alternatives().isEmpty() && !alternativesApproved(bill)) return;
        refillChoice = refillChoice == null ? bill : combineBills(refillChoice, bill);
        // Expansion has its own checked prefix and can advance independently.
        retainedSupply = refillChoice;
    }

    private boolean offeredOpening;

    private void stepSupplySearch() {
        if ((completeDomain() && originalProofComplete()) || captureExcludesStock()) supplySearch.originalClosed();
        if (!supplySearch.step() && (missingPreview || !supplySearch.blocked())) {
            // The price and balance passes can outlive the first fully
            // checked bill. Publish that word now, without claiming that
            // a purchase is necessary or that the active view is complete.
            if (missingPreview && !offeredOpening && supplySearch.result() != null) {
                offeredOpening = true;
                var paid = offered(supplySearch.result());
                if (latest().plan() == null && PlanRetention.preview(paid)) {
                    long bytes = supplySearch.takeOpeningCharge();
                    if (bytes > 0) {
                        supplyBytes += bytes;
                        admitBill(terminalBill(metadata(paid, paid.restrictedChoice())));
                    }
                }
            }
            return;
        }
        cyclicStockTried |= supplySearch.fundedStockTried();
        boolean blocked = supplySearch.blocked(), tight = supplySearch.tight();
        if (blocked) tryStockFirst = false;
        boolean tightTransfer = supplySearch.tightTransfer();
        var proposal = takeSupplyResult();
        boolean funded = proposal != null && proposal.status().executable();
        if (blocked && missingPreview && proposal != null && !funded &&
                !tight && !tightTransfer && balance != null) {
            // Evidence that buying is necessary does not price the best
            // schedule. Keep the live independent price/stock continuation.
            approve(proposal);
            admitBill(proposal);
            retainVerifiedSupply(terminalBill(proposal));
            best = proposal;
            return;
        }
        if (funded || blocked && (!missingPreview || proposal != null)) {
            if (balance != null) { balance.close(); balance = null; }
            if (funded) {
                acceptCountPlan(proposal, PlanningBudget.CandidateOrigin.INTEGER_COUNTS);
            } else {
                // Before the first region neither the proof nor the firing
                // vector consulted the catalyst policy. Keep the minimal
                // seed refinement that would otherwise run on the last trial.
                if (requestTrial && sourceStep == SourceStep.BALANCE_ENTRY && best == null && missingPreview) {
                    independentSupply = true;
                }
                if (tight) terminalMinimum = proposal;
                else if (tightTransfer) {
                    returnMinimum = proposal;
                    retainSourceTrade();
                }
                candidate = proposal;
                if (missingPreview) approve(proposal);
                beginMissingPreview();
            }
            return;
        }
        // Failing to exclude a zero-purchase execution keeps the funded
        // portfolio alive. The replayed alternative is only a conditional bill.
        if (proposal != null && missingPreview)
            retainConditionalSupply(terminalBill(proposal));
        if (balance == null) {
            if (inventoryBlocked()) beginMissingPreview();
            else resumeAfterBalance();
        }
    }

    private void resumeAfterBalance() {
        if (sourceStep == SourceStep.BALANCE_ENTRY) {
            solveRegions();
            // A selected region can consume the entire request budget
            // while another source is already payable from stock.
            if (tryStockFirst) scoutAllocation();
        } else if (balanceBeforeRouting && series != null) sourceStep = SourceStep.SERIES;
        else afterSolve();
    }

    // A minimum joint purchase can use more of a particular input.
    // Replay the original route independently before offering it.
    private void retainSourceTrade() {
        if (candidate != null && !candidate.missingExact().isEmpty()) displacedSource = candidate;
    }

    private boolean advanceBalance() {
        if (supplySearch == null) return balance.step();
        var previous = budget.parked(supplySearch);
        try { return balance.step(); }
        finally { budget.parked(previous); }
    }

    private void stepBalance() {
        if (balance == null) {
            resumeAfterBalance();
            return;
        }
        if (RefillEffort.assess(completeDomain() && inventoryBlocked(), expandAllocations, latest().plan(), null).stop(balance)) {
            balance.close();
            balance = null;
            if (supplySearch == null) beginMissingPreview();
            return;
        }
        if (!inventoryBlocked() && balance.preferCounts() && !balance.checking() &&
                !countAttempted && !quantityDeferred && !external.contains(target)) {
            if (captureHasBill()) {
                balance.close();
                balance = null;
                beginMissingPreview();
                return;
            }
            startCountSearch();
        }
        GraphPlan<K> plan = null;
        try {
            if (!advanceBalance()) {
                if (balance.paymentPending()) requestPayment();
                return;
            }
            plan = offered(balance.result());
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
        }
        boolean tight = balance.tight();
        boolean joint = balance.jointBill();
        tryStockFirst = plan == null && sourceStep == SourceStep.BALANCE_ENTRY && !allocationAttempted &&
                balance.stockSearchUseful();
        if (plan != null && !plan.status().executable()) receiveShortage(plan, balance.assembly(), false);
        balance.close();
        balance = null;
        if (plan == null) {
            if (supplySearch == null) {
                if (inventoryBlocked()) beginMissingPreview();
                else resumeAfterBalance();
            }
            return;
        }
        if (supplySearch != null) {
            if (plan.status().executable()) {
                supplySearch.close();
                supplySearch = null;
            } else {
                collectSupplyResult();
                if (verified != null && verified.status().executable()) {
                    acceptCountPlan(verified, PlanningBudget.CandidateOrigin.INTEGER_COUNTS);
                    return;
                }
            }
        }
        if (plan.status().executable()) {
            acceptCountPlan(plan, PlanningBudget.CandidateOrigin.ALLOCATION);
        } else {
            budget.note("quantity", tight ? "balanced batches meet terminal price bounds" :
                    "positive terminal price bound; verified conditional schedule");
            if (joint) {
                if (tight) jointMinimum = plan;
                retainSourceTrade();
            }
            candidate = plan;
            if (tight) terminalMinimum = plan;
            beginMissingPreview();
        }
    }

    /** The shortage proof and a usable bill are different facts. A
     * private return pool can require a starter even if it has a producer.
     * Its cycle annotation is optional and cannot be inferred here. */
    private void receiveShortage(GraphPlan<K> plan, AllocationSearch.Candidate<K> assembly, boolean returnPool) {
        blockInventory();
        if (!missingPreview || verified != null && verified.status().executable() ||
                !assembly.checkedBill(plan, compiler, stock, external) ||
                !returnPool && !assembly.terminalDeficits()) return;
        var bill = assembly.terminalDeficits() ? terminalBill(plan) : plan;
        if (verified != null && productionApproved(verified) && refillBoundaryReady(verified)) {
            // Ranking two checked words does not prove that one purchase
            // dominates the other. Keep both through a cut before pricing.
            var leader = PlanRetention.interruptedRefill(bill, verified, budget);
            var other = leader == verified ? bill : verified;
            if (!PlanRetention.sameArchive(leader, other)) retainVerifiedSupply(other);
            bill = leader;
        }
        approve(bill);
        admitBill(bill);
        refillBoundaryPending = false;
    }

    // A complete physical bill is useful while stock-only search continues.
    // A failed packing heuristic does not close the original inventory.
    private void collectSeriesBill() {
        if (!missingPreview || !series.directBill()) return;
        var previous = positiveRefillVerified;
        var offer = terminalBill(offered(series.result()));
        if (previous != null) {
            if (refillChoice != previous || !PlanRetention.preview(previous) ||
                    !previous.alternatives().isEmpty() && !alternativesApproved(previous)) return;
            // A verified one-unit purchase can lead the comparison without
            // implying that a different material is more expensive. Keep
            // the earlier word live until the metered frontier decides.
            offer = metadata(offer, offer.restrictedChoice());
            var lead = PlanRetention.unitBill(offer) && !PlanRetention.unitBill(previous) ? offer : previous;
            seriesBills = RefillPublication.merge(previous, offer, lead, budget);
        }
        paidWitnessMemory += series.takeWitnessBytes();
        if (seriesBills == null) retainPositiveRefill(offer);
        else publishSeriesBills();
        earlyPayment = EarlyPayment.RETIRED;
    }

    private void publishSeriesBills() {
        var bill = offered(seriesBills.result());
        if (PlanRetention.sameArchive(bill, positiveRefillVerified)) return;
        alternativesVerified = bill;
        retainPositiveRefill(bill);
        selectArchive(positiveRefillVerified, completeDomain());
    }

    private void stepSeries() {
        GraphPlan<K> proposal = null;
        boolean minimal = false;
        try {
            if (!series.step()) {
                // A failed greedy scan can still be followed by the joint
                // balance trial. Retain the optional repair as continuation.
                if (sourceStep == SourceStep.SERIES && !balanceBeforeRouting && series.deferredRouting()) {
                    balanceBeforeRouting = true;
                    startBalanceOrPricing(SourceStep.BALANCE_REPAIR);
                }
                return;
            }
            proposal = offered(series.result());
            minimal = series.minimumShortfall();
            if (!minimal) collectSeriesBill();
            if (seriesBills != null) {
                if (!seriesBills.step()) return;
                publishSeriesBills();
                seriesBills.close();
                seriesBills = null;
            }
            if (sourceStep != SourceStep.RETURN_SERIES && !minimal && proposal != null && !proposal.missingExact().isEmpty()) {
                if (seriesComparison == null) seriesComparison = new RefillFrontier.Comparison<>(proposal, candidate, budget);
                if (!seriesComparison.step()) return;
                if (seriesComparison.improvesMissing()) candidate = proposal;
            }
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
        }
        seriesComparison = null;
        if (minimal) receiveShortage(proposal, series.assembly(), series.hasReturns());
        boolean returned = series.hasReturns();
        terminalLots |= series.packing();
        if (series.mandatoryDebits()) mandatoryShipment = proposal;
        series.close();
        series = null;
        if (proposal != null && proposal.status().executable()) {
            acceptCountPlan(proposal, PlanningBudget.CandidateOrigin.ALLOCATION);
            return;
        }
        if (minimal) {
            budget.note("quantity", "series minimum exceeds opening stock");
            candidate = proposal;
            if (returned) returnMinimum = proposal;
            else terminalMinimum = proposal;
            beginMissingPreview();
            return;
        }
        if (sourceStep == SourceStep.RETURN_SERIES) {
            if (!startCoupledCounts()) solveRegions();
            return;
        }
        // The pooled single-output cover has first refusal on a DAG.
        // Unselected suppliers can still hide coupled co-products.
        if (terminalLots || balanceBeforeRouting || !startBalanceOrPricing(SourceStep.BALANCE_REPAIR)) afterSolve();
    }

    private void stepFlowReplay() {
        try {
            if (flowReplay.advance() != TaskState.FINISHED) return;
            if (flowReplay.accepted() != null) {
                result = approve(flowReplay.accepted());
                budget.note("acyclic_unit_flow", "verified; missing_keys=" + result.missingExact().size());
                budget.phase(PlanningBudget.Phase.COMPLETE);
            }
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
        }
        discardFlowReplay();
    }

    private void discardFlowReplay() {
        if (flowReplay != null) flowReplay.close();
        flowReplay = null;
        if (sourceStep == SourceStep.UNIT_FLOW) sourceStep = result == null ? SourceStep.SELECT : SourceStep.DELIVER;
    }

    // A conditional word may have paid for exactly this opening and
    // bill before seed optimization. A second verified program can add
    // an explicit return guarantee without changing a single withdrawal.
    // Keep the new program, not a certificate on the old program.
    private GraphPlan<K> seedReceipt;

    private <V> boolean samePayment(Map<K, V> left, Map<K, V> right) {
        if (left == right) return true;
        if (left.size() != right.size()) return false;
        for (var entry : left.entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (!entry.getValue().equals(right.get(entry.getKey()))) return false;
        }
        return true;
    }

    private void publishSeedWinner(GraphPlan<K> winner) {
        if (!productionApproved(winner) && !seedOptimization.productionVerifiedResult(winner)) return;
        if (PlanRetention.sameWitness(seedReceipt, winner) &&
                PlanRetention.strongerSeedEvidence(winner, refillChoice)) {
            refillChoice = winner.alternatives().isEmpty() ? winner : metadata(winner, winner.withAlternatives(List.of()));
            improvePrimary(refillChoice);
        }
        // A seed improvement may add a nondominated alternative while
        // leaving the primary untouched. Preserve this entire checked prefix
        // before a later expansion, cancellation or archive merge can fail.
        if (seedEntryApproved && !winner.alternatives().isEmpty() && publishable(winner) &&
                winner.alternatives().stream().allMatch(this::publishable)) {
            var status = winner.status().conditional();
            selectArchive(metadata(winner, winner.reportedInDomain(status,
                    winner.searchNodes(), winner.planningNanos())), completeDomain());
        } else publishImprovement(winner);
    }

    // A bound belongs to one approved net-production witness, including
    // seed-proof metadata copies. It cannot follow a new order, binding or bill.
    private boolean verifiedMinimum(GraphPlan<K> bound, GraphPlan<K> plan) {
        return PlanRetention.sameWitness(bound, plan) && plan.netProductionVerified() && productionApproved(plan);
    }

    private boolean publishable(GraphPlan<K> plan) {
        return plan.status().executable() || missingPreview && refillBoundaryReady(plan) &&
                (verifiedMinimum(returnMinimum, plan) || !CountPrefix.hasProducibleMissing(compiler, plan));
    }

    private void publishImprovement(GraphPlan<K> plan) {
        if (publishable(plan)) publishTrial(plan);
    }

    // A coordinator can receive a later revision of an execution word
    // already improved by a parallel order trial. Apply that checked
    // replacement to the live channel as well as the terminal handoff.
    private void selectArchive(GraphPlan<K> plan, boolean exact) {
        outcomes.selectArchive(programs == null ? plan : programs.retained(plan), exact);
    }

    // Never import unverified options from a primary-only notification.
    private void improvePrimary(GraphPlan<K> plan) {
        if (programs == null || !programs.superseded(plan)) outcomes.improve(plan, completeDomain());
    }

    // A local improvement need not beat the request's incumbent. Only
    // the primary of a trial has been checked here. Preserve incomparable
    // choices until the owning frontier finishes its metered comparison.
    private void publishTrial(GraphPlan<K> plan) {
        var previous = latest().plan();
        if (plan.status().executable() || !PlanRetention.preview(refillChoice) ||
                !PlanRetention.preview(previous) || PlanRetention.sameWitness(previous, plan)) {
            improvePrimary(plan);
            return;
        }
        if (!plan.alternatives().isEmpty()) plan = metadata(plan, plan.withAlternatives(List.of()));
        if (!plan.status().conditionalPreview())
            plan = metadata(plan, plan.reportedInDomain(plan.status().conditional(), plan.searchNodes(), plan.planningNanos()));
        // The producing search owns comparison. A handoff never starts a
        // second unresumable comparison on the last work unit.
        selectArchive(combineBills(previous, plan), completeDomain());
    }

    private GraphPlan<K> combineBills(GraphPlan<K> saved, GraphPlan<K> next) {
        // A root inventory proof may arrive between the two physical
        // receipts, including during interrupted harvesting. Apply it to
        // both primaries before comparing them. Otherwise the later receipt
        // can displace the incumbent solely because it saw the proof first.
        if (saved.status().conditionalPreview() != next.status().conditionalPreview() && completeDomain() && originalProofComplete()) {
            if (saved.status().conditionalPreview()) saved = provenBill(saved);
            else next = provenBill(next);
        } else if (!completeDomain()) {
            saved = saved.withStatus(saved.status().conditional());
            next = next.withStatus(next.status().conditional());
        }
        return RefillPublication.interrupted(saved, next, budget);
    }

    private GraphPlan<K> takeSeedWinner() {
        var winner = offered(seedOptimization.result());
        // Entry, changed primary and alternative words have separate proofs.
        if (productionApproved(winner) || seedOptimization.productionVerifiedResult(winner)) {
            // The seed archive admits only physically checked replacements.
            // Demotion is safe only when its starting archive was approved too.
            if (seedEntryApproved) alternativesVerified = winner;
            approve(winner);
        }
        seedOptimization.close();
        seedOptimization = null;
        seedReceipt = null;
        return winner;
    }

    private boolean stepSeedOptimization() {
        if (!seedOptimization.step()) return false;
        result = takeSeedWinner();
        if (expandMissing(result)) { result = null; return false; }
        if (missingPreview) result = terminalBill(result);
        discardQuantityAnalysis();
        budget.phase(PlanningBudget.Phase.COMPLETE);
        sourceStep = SourceStep.DELIVER;
        return true;
    }

    private void stepStockView() {
        if (!stockView.step()) return;
        if (stockView.confirmedInfeasible()) {
            blockInventory();
            stockView.close();
            stockView = null;
            if (best != null && !best.missingExact().isEmpty()) candidate = best;
            beginMissingPreview();
            return;
        }
        var proposal = offered(stockView.result());
        if (proposal == null) {
            stockView.close();
            stockView = null;
            return;
        }
        boolean paid = stockView.verifiedSupport() == proposal;
        if (paid && proposal.status().executable() && proposal.missingExact().isEmpty()) approve(proposal);
        review(Producer.STOCK_VIEW, proposal, paid ? PlanningBudget.CandidateOrigin.SUPPORT_NEIGHBORHOOD :
                PlanningBudget.CandidateOrigin.STOCK_VIEW);
    }

    private boolean stepOutputView() {
        if (!outputView.step()) return false;
        var proposal = offered(outputView.result());
        outputViewTried |= outputView.attempted();
        outputView.close();
        outputView = null;
        if (proposal != null) {
            beginVerifiedProposal(proposal, PlanningBudget.CandidateOrigin.SOURCE_GRAPH);
        } else if (captureExcludesStock() || Boolean.TRUE.equals(quantityBlocked)) {
            beginMissingPreview();
        } else {
            startupAfterSources(true);
        }
        return true;
    }

    private void publishExpansion(GraphPlan<K> plan) {
        if (plan == null || !plan.netProductionVerified()) return;
        if (missingExpansion.incorporated(refillChoice)) refillChoice = null;
        if (missingPreview && !plan.status().executable() && !plan.alternatives().isEmpty() &&
                missingExpansion.checkedOptions(plan) && (refillChoice == null ||
                PlanRetention.sameWitness(refillChoice, plan) || PlanRetention.sameWitness(latest().plan(), plan))) {
            // A primary-only notification would erase an already checked
            // option when the parent is interrupted before final selection.
            selectArchive(plan, completeDomain() && originalProofComplete());
            return;
        }
        if (plan.status().executable() || missingPreview && PlanRetention.preview(plan)) publishTrial(plan);
    }

    private boolean stepMissingExpansion(PlanningScheduler.Slice slice) {
        // Every proposal was priced at the original inventory. Production
        // credit is a separate constraint, including when borrowing the target.
        if (deferRefillView || graphMode == GraphMode.ACYCLIC || refillChoice != null || displacedSource != null)
            missingExpansion.deferDiagnostics();
        if (completeDomain() && outcomes.latest().status().originalInfeasible()) missingExpansion.originalBlocked();
        if (slice != null && slice.parallelism() > 1 && budget.proofJournal() == null) {
            preparation = missingExpansion.prepare(slice, outcomes);
            if (preparation != null) return false;
        }
        if (!missingExpansion.step()) return false;
        result = offered(missingExpansion.result());
        if (result == null) {
            result = interrupted(PlanningStatus.stopped(PlanningStatus.Stop.AMOUNT_LIMIT));
            return true;
        }
        if (missingExpansion.checkedOptions(result)) alternativesVerified = result;
        refillBoundaryPending = false;
        if (missingExpansion.rotatedOpening(refillChoice)) preferredRotation = result;
        if (result.netProductionVerified()) {
            productionVerified = result;
            admitBill(result);
        }
        if (result != null && !result.missingExact().isEmpty()) {
            if (refillView != null) refillView.close();
            refillView = missingExpansion.takeDiagnostics();
        }
        missingExpansion.close();
        missingExpansion = null;
        discardQuantityAnalysis();
        sourceStep = SourceStep.DELIVER;
        return true;
    }

    private boolean startCoproducts(GraphPlan<K> plan) {
        if (coproductsTried || graph == null || graph.recipes().size() < 2 || !productionApproved(plan) ||
                !budget.algorithmEnabled(GraphCoproducts.ID) ||
                graph.regions().stream().anyMatch(GraphCompiler.Region::cyclic)) return false;
        if (!plan.status().executable()) publishImprovement(plan);
        coproductsTried = true;
        coproducts = new GraphCoproducts<>(compiler, graph, plan, stock, requiredSeeds, external, forceCraft, budget);
        sourceStep = SourceStep.COPRODUCTS;
        return true;
    }

    private boolean advanceCoproducts() {
        var before = coproducts.candidate();
        var state = coproducts.advance();
        var proposal = coproducts.candidate();
        var original = coproducts.base();
        if (before != proposal) {
            // The physical witness is already paid. Comparing it can be
            // suspended or interrupted and cannot revoke this evidence.
            paidWitnessMemory += coproducts.takeCharge();
            if (proposal.status().executable() && !original.status().executable()) approve(proposal);
            else if (!proposal.status().executable() && publishable(proposal)) {
                retainVerifiedSupply(proposal);
                if (refillChoice != null) selectArchive(refillChoice, false);
            }
        }
        if (state != TaskState.FINISHED) return false;
        boolean accept = coproducts.preferProposal();
        if (!original.status().executable() && coproducts.incomparable() && publishable(original))
            retainVerifiedSupply(original);
        closeCoproducts();
        if (!accept) return original.status().executable() ? refineShipment() : refineShortage();

        if (verifying != null) verifying.close();
        verifying = null;
        publishImprovement(proposal);
        if (proposal.status().executable()) {
            beginVerifiedProposal(proposal, PlanningBudget.CandidateOrigin.INTEGER_COUNTS);
        } else {
            best = approve(proposal);
            verifyMissing();
        }
        budget.note("shared_counts", "componentwise_improvement");
        return false;
    }

    private void closeCoproducts() {
        if (coproducts != null) coproducts.close();
        coproducts = null;
    }

    // Remember the generating service before validation takes its own turn.
    // A count child can carry finer attribution than the current graph ticket.
    private GraphPlan<K> offered(GraphPlan<K> plan) {
        if (plan != null && budget.tracingAlgorithms() && !budget.hasSource(plan)) budget.attribute(plan);
        return plan;
    }

    private GraphPlan<K> terminalBill(GraphPlan<K> plan) {
        return metadata(plan, PlanRetention.terminalResult(plan));
    }

    private GraphPlan<K> metadata(GraphPlan<K> source, GraphPlan<K> copy) {
        budget.inherit(copy, source);
        return copy;
    }

    /** The accepted primary for this exact contract, before optional
     * improvements. Local bounds and unverified search proposals stay here. */
    private GraphPlan<K> approve(GraphPlan<K> plan) {
        verified = productionVerified = plan;
        // A funded word can still require rebasing or terminal expansion.
        // Bills are admitted separately after those checks.
        if (plan.status().executable()) outcomes.witness(plan, completeDomain());
        return plan;
    }

    private void admitBill(GraphPlan<K> plan) {
        if (!missingPreview || !PlanRetention.preview(plan)) return;
        if (!plan.alternatives().isEmpty() && alternativesApproved(plan) &&
                (latest().plan() == null || PlanRetention.sameWitness(latest().plan(), plan))) {
            selectArchive(plan, false);
        } else outcomes.witness(plan, completeDomain());
    }

    private boolean productionApproved(GraphPlan<K> plan) {
        return PlanRetention.sameWitness(productionVerified, plan);
    }

    private boolean alternativesApproved(GraphPlan<K> plan) {
        if (refillPublication != null && plan == refillPublication.result()) return true;
        return PlanRetention.sameArchive(retainedSupply, plan) || PlanRetention.sameArchive(alternativesVerified, plan) ||
                PlanRetention.sameArchive(supplyReceipt, plan) ||
                PlanRetention.sameArchive(positiveOptionsApproved, plan);
    }

    private boolean conditionalRefillMayReplace(GraphPlan<K> plan) {
        var state = plan.status();
        if (state.originalInfeasible()) return missingPreview && originalProofComplete() &&
                PlanRetention.preview(positiveRefillVerified);
        return !state.executable() && state.stop() != PlanningStatus.Stop.UNSUPPORTED_PATTERN_SEMANTICS;
    }

    private boolean refillBoundaryReady(GraphPlan<K> plan) {
        return !refillBoundaryPending || plan.status().executable() || plan == positiveRefillVerified;
    }

    private GraphPlan<K> retainWitness(GraphPlan<K> terminal) {
        if (terminal.status().executable() || !terminal.missingExact().isEmpty() || !conditionalRefillMayReplace(terminal))
            return terminal;
        if (verified != null && productionApproved(verified) && refillBoundaryReady(verified)) return verified;
        if (positiveRefillVerified != null) return productionVerified = positiveRefillVerified;
        return terminal;
    }

    private boolean needsProductionProof(GraphPlan<K> plan) {
        return forceCraft && (plan.status().executable() || !plan.missingExact().isEmpty());
    }

    /** Delivery funded by supplied target stock is not a manufacturing witness.
     * Optional material choices carry the same full request obligations. */
    private boolean finishResult() {
        if (display == null) {
            if (!selectFinalResult()) return false;
            admitBill(result);
            if (deferRefillView || !PlanRetention.preview(result)) return true;
            if (refillView != null) display = refillView.select(result);
            else if (graphMode == GraphMode.ACYCLIC)
                display = new RefillBoundaryDiagnostics<>(result, compiler, null, budget);
            else return true;
        }
        if (!display.step()) return false;
        collectDisplay();
        return true;
    }

    private void selectDisplay() {
        var settled = selection;
        selection = null;
        var selected = settled.result();
        if (selected != result) {
            result = approve(alternativesVerified = selected);
            selectArchive(result, false);
        }
    }

    private void collectDisplay() {
        // The choice and all options were committed before labeling began.
        result = approve(alternativesVerified = display.result());
        display.close();
        display = null;
        if (refillView != null) refillView.close();
        refillView = null;
    }

    private boolean selectFinalResult() {
        if (refillPublication == null) {
            if (!verifyFinalProduction()) return false;
            if (result.status().executable() || result.missingExact().isEmpty()) return true;
            // Relabelling this exact verified bill after a stock proof
            // creates no new binding or alternative to replay.
            if (refillChoice != null && !PlanRetention.sameArchive(refillChoice, result) && result != positiveRefillVerified) {
                refillPublication = new RefillPublication<>(refillChoice, result, budget).preferTerminal(compiler);
                // Publishing an early invoice cannot give it permanent priority
                // over an attained bound on a different set of terminals.
                if (verifiedMinimum(terminalMinimum, result) || verifiedMinimum(returnMinimum, result)
                        || PlanRetention.sameWitness(preferredRotation, result))
                    refillPublication.preferProposal();
            } else if (displacedSource != null && result.alternatives().isEmpty())
                refillPublication = new RefillPublication<>(result, displacedSource, budget).terminalTrade();
            else return true;
            refillPublication.review(new RefillWitnessCheck<>(compiler, stock, external, requiredSeeds, Set.of(),
                    forceCraft, budget), this::alternativesApproved);
        }
        boolean complete = refillPublication.step();
        // The new prefix and the previous, fully verified archive have
        // distinct receipts. Do not revoke either one during a rebuild.
        var committed = refillPublication.result();
        if (refillChoice != committed) {
            refillChoice = committed;
        if (committed.status().executable() || missingPreview) selectArchive(committed, false);
        }
        if (!complete) return false;
        alternativesVerified = refillChoice;
        closeRefillPublication();
        result = approve(refillChoice);
        return true;
    }

    private void closeRefillPublication() {
        displacedSource = null;
        if (refillPublication != null) refillPublication.close();
        refillPublication = null;
    }

    private boolean verifyFinalProduction() {
        if (deliveryReview == null) {
            result = retainWitness(result);
            if (!needsProductionProof(result)) return true;
            boolean primaryApproved = productionApproved(result);
            if (primaryApproved && (result.alternatives().isEmpty() || alternativesApproved(result))) return true;
            deliveryReview = new GraphDeliveryReview<>(result, primaryApproved, target, amount, preserve,
                    budget, new RefillWitnessCheck<>(compiler, stock, external, requiredSeeds, Set.of(),
                            true, budget, this::verifyWithAssembly));
            if (primaryApproved) approve(deliveryReview.prefix());
        }
        var previous = deliveryReview.prefix();
        var state = deliveryReview.advance();
        var reviewed = deliveryReview.prefix();
        if (reviewed != previous) {
            // A later sibling can be the first actual delivery. Preserve its
            // own receipt immediately, even if the next option is interrupted.
            if (!PlanRetention.sameWitness(previous, reviewed)) admitBill(approve(reviewed));
            else if ((reviewed.status().executable() || missingPreview) && refillBoundaryReady(verified))
                selectArchive(reviewed, false);
        }
        if (state != TaskState.FINISHED) return false;

        String rejection = deliveryReview.rejection();
        abandonFinalProduction();
        if (rejection == null) result = approve(alternativesVerified = reviewed);
        else {
            result = originalProofComplete() ? withoutMissingPreview(rejection) :
                    failure(PlanningStatus.unresolved(outcomes.latest().status().model()));
            result = retainWitness(result);
        }
        return true;
    }


    // Keep these cold preview phases out of the coordinator's hot method. Its
    // bytecode must stay small enough for ordinary JVM compilation policies.
    private void selectMissingPreview() {
        if (previewSelection != null) {
            if (!previewSelection.step()) return;
            best = previewSelection.result();
            previewSelection = null;
        }
        // Comparison never makes a preview executable. The chosen word still
        // passes funded verification and base-material expansion before publication.
        verifyMissing();
    }

    private boolean reviewing(Producer producer) {
        return validation != null && validation.producer == producer;
    }

    private void review(Producer producer, GraphPlan<K> proposal, PlanningBudget.CandidateOrigin origin) {
        if (validation != null) throw new IllegalStateException("Previous candidate has no validation outcome");
        validation = new GraphProposalReview<>(producer, offered(proposal), origin, requiredSeeds,
                forceCraft && !productionApproved(proposal), budget);
        validation.begin(this::verifyWithAssembly);
    }

    private void beginVerification(PlanningBudget.CandidateOrigin origin) {
        review(Producer.SOURCE, candidate, origin);
    }

    /** These internal producers already checked the original request's funded
     * word, seed obligations and forced production. Retain their incumbent
     * before releasing the producer's slot: a deadline during the coordinator's
     * repeated verification cannot erase it. Ordinary source/stock-view
     * proposals still require that verification before becoming incumbents. */
    private void beginVerifiedProposal(GraphPlan<K> proposal, PlanningBudget.CandidateOrigin origin) {
        candidate = proposal;
        if (proposal.status().executable() && proposal.missingExact().isEmpty()) approve(proposal);
        beginVerification(origin);
    }

    private PlanningCostTrace.Origin costOrigin() {
        return switch (sourceStep) {
            case SELECT, COMPILE, REGIONS, ALTERNATIVES, CONFLICT, PRICE, FIRST_SUPPLY, SUPPORT -> PlanningCostTrace.Origin.SOURCE_GRAPH;
            case STARTUP -> bootstrap == null ? PlanningCostTrace.Origin.SOURCE_GRAPH : PlanningCostTrace.Origin.BOOTSTRAP;
            case SERIES, BALANCE_ENTRY, BALANCE_REPAIR, RETURN_SERIES, CYCLE -> PlanningCostTrace.Origin.ALLOCATION;
            case SEEDS -> PlanningCostTrace.Origin.SEED_OPTIMIZATION;
            default -> PlanningCostTrace.Origin.COORDINATOR;
        };
    }

    private void retireStockFrontier() {
        stockView.close();
        stockView = null;
        budget.note("stock_view", "released_for_final_validation; memory_pressure");
    }

    private void finishObservation(PlanningBudget.CandidateOutcome outcome) {
        var checked = validation;
        validation = null;
        if (checked != null) checked.finish(outcome);
    }

    private void startCountSearch() {
        if (countAttempted) return;
        countAttempted = true;
        if (!budget.algorithmEnabled(Service.COUNTS.id)) {
            if (balance == null && !allocationAttempted) scoutAllocation();
            return;
        }
        // The count strategy can transfer its immutable model and explanations
        // without rebuilding a second closure before a cheap DP/Boolean hit.
        if (proofs == null) proofs = new OrderProofs<>(null, budget);
        if (allocating != null) allocating.proofs(proofs);
        budget.note("integer_counts", "start");
        try (var costs = budget.trace(PlanningCostTrace.Origin.INTEGER_COUNTS, PlanningCostTrace.Stage.PREPARE)) {
            countSearch = stockView == null ? null : stockView.takeFullSearch(compiler, target, amount, stock, requiredSeeds,
                    external, Set.of(), preserve, forceCraft, budget, started, proofs);
            if (countSearch == null) {
                countSearch = IntegerCountSearch.forOrder(orderModel(), preserve, started);
            } else if (orderModel != null && orderModel.model() == null) {
                // The transferred full search already supplied its model.
                // No consumer still needs a partially built source model.
                orderModel.close();
                orderModel = null;
            }
            countSearch.forward(outcomes, publicationScope());
        }
        if (balance == null && !allocationAttempted) scoutAllocation();
    }

    private void scoutAllocation() {
        if (allocationAttempted) return;
        allocationAttempted = true;
        if (!budget.algorithmEnabled(Service.ALLOCATION.id)) {
            if (!countAttempted) startCountSearch();
            return;
        }
        allocating = newAllocation().proofs(proofs);
        budget.note("allocation", "ready");
    }

    private void beginMissingPreview() {
        discardQuantityAnalysis();
        if (allocating != null) allocating.discard();
        allocating = null;
        // Another frontier may settle the inventory question while this
        // request is already pricing a bill. Keep its cursor, archive and
        // workspace. New paid options use the existing approval gate.
        if (missingExpansion != null) {
            inheritApproval();
            sourceStep = SourceStep.PAYMENTS;
            return;
        }
        if (!missingPreview) {
            budget.note("missing_preview", "omitted_by_view_owner; local_proof_retained");
            // The owner interprets this local result. Do not publish a global
            // failure detail from a restricted coordinate/coverage view.
            result = failure(PlanningStatus.infeasible());
            return;
        }
        if (candidate != null && !candidate.missingExact().isEmpty()) {
            if (best != null && best != candidate && !best.missingExact().isEmpty())
                previewSelection = new RefillPreviewSelection<>(best, candidate, budget);
            else best = candidate;
        }
        if (best != null && !best.missingExact().isEmpty()) {
            budget.note("missing_preview", "order_proven_infeasible; reuse_solver_witness; backward_requirements");
            sourceStep = SourceStep.PREVIEW;
        } else {
            refillBoundaryPending = true;
            // Resume the very same priced prefix. Do not build a second
            // order/model after the inventory proof catches up.
            earlyPayment = EarlyPayment.RETIRED;
            if (positiveRefill != null) {
                missingExpansion = positiveRefill;
                positiveRefill = null;
            } else if (positiveRefillRetained != null) {
                missingExpansion = positiveRefillRetained;
                positiveRefillRetained = null;
            } else {
                missingExpansion = CountPayments.fromRequest(compiler, target, amount, stock, external,
                        requiredSeeds, Set.of(), preserve, forceCraft, budget);
            }
            missingExpansion.exploreAllocations(expandAllocations).publishTo(this::publishExpansion);
            // Resume ownership of the early invoice too. Merging it again
            // after expansion would give the displaced price first choice.
            inheritApproval();

            budget.note("missing_preview", "order_proven_infeasible; from_goals; backward_requirements");
            sourceStep = SourceStep.PAYMENTS;
        }
    }

    /** Inventory proof for exactly this compiler, independent of any
     * positive bill found while optional refill optimization runs. */
    // Terminal absence in the optimistic activation closure is a proof
    // even when the amount and ordering models ran out of space. Keep
    // their scheduling states separate from this publication predicate.
    private boolean inventoryBlocked() {
        // A covered zero-credit layer can complete before reconstructing
        // or pricing the supply witness. Neither timeout nor an empty path
        // is evidence of coverage.
        return outcomes.latest().status().originalInfeasible() ||
                Boolean.TRUE.equals(quantityBlocked) || Boolean.TRUE.equals(stockBlocked) ||
                proofs != null && proofs.rootBlocked() || opening != null && opening.stockExhausted();
    }

    private PlanChannel.Scope publicationScope() {
        return completeDomain() ? PlanChannel.Scope.EXACT : PlanChannel.Scope.SUBSET;
    }

    private boolean completeDomain() {
        return graphMode == GraphMode.FULL;
    }

    private void blockInventory() {
        quantityBlocked = true;
        if (completeDomain()) outcomes.proveOriginal();
    }

    boolean originalProofComplete() {
        return outcomes.latest().status().originalInfeasible() ||
                completeDomain() && inventoryBlocked() && (result == null || !result.status().executable());
    }

    // A bootstrap or a restricted recipe domain may close its own inventory
    // while sharing the outer order's budget. Keep the actual stop visible.
    private void inventoryFailure(String detail) {
        if (originalProofComplete()) budget.failureDetail("PROVEN_INFEASIBLE: " + detail);
        else budget.note("restricted_inventory", "mode=" + graphMode + "; " + detail);
    }

    private GraphPlan<K> withoutMissingPreview(String detail) {
        inventoryFailure("captured inventory cannot fulfill order; MISSING_PREVIEW_UNAVAILABLE: " + detail);
        return failure(PlanningStatus.infeasible());
    }

    private AllocationSearch<K> newAllocation() {
        try (var costs = budget.trace(PlanningCostTrace.Origin.ALLOCATION, PlanningCostTrace.Stage.PREPARE)) {
            return new AllocationSearch<>(compiler, target, amount, stock, external, requiredSeeds,
                    preserve, forceCraft, Set.of(), budget, started);
        }
    }

    private CountOrderModel<K> orderModel() {
        if (proofs == null) proofs = new OrderProofs<>(null, budget);
        if (orderModel == null || countSearch == null && orderModel.canRetry()) {
            if (orderModel != null) orderModel.close();
            orderModel = new CountOrderModel<>(compiler, order, budget, proofs);
        }
        return orderModel;
    }

    private boolean ensureProofs() {
        if (proofAttempted || proofs != null && proofs.model != null) return true;
        try (var costs = budget.trace(PlanningCostTrace.Stage.PREPARE)) {
            if (!orderModel().step()) return false;
        }
        proofAttempted = true;
        return true;
    }

    private boolean optimizeSeeds(GraphPlan<K> plan) {
        if (graphMode != GraphMode.FULL || seedAttempted || !preserve || plan.seeds().isEmpty() ||
                !budget.algorithmEnabled(SourceStep.SEEDS.id)) return false;
        if (!independentSupply && catalystPolicy.parallelism() != 1) {
            if (plan.status().executable()) return false;
            boolean unfundedParallelSeed = false;
            for (var entry : plan.seeds().entrySet()) {
                budget.charge(1);
                if (entry.getValue() > requiredSeeds.getOrDefault(entry.getKey(), 0L) &&
                        plan.missingExact().containsKey(entry.getKey())) { unfundedParallelSeed = true; break; }
            }
            if (!unfundedParallelSeed) return false;
        }
        seedAttempted = true;
        // A seed cardinality proof may outlive the complete search. Offer a
        // funded word in parallel, without borrowing the seed proof.
        if (refillChoice == null && !publishable(plan)) requestPayment(plan);
        seedEntryApproved = productionApproved(plan) &&
                (plan.alternatives().isEmpty() || alternativesApproved(plan));
        // A smaller seed support can require a different purchase. Preserve
        // the attained refill bound independently of that second objective.
        if (refillChoice == null && seedEntryApproved && verifiedMinimum(returnMinimum, plan))
            refillChoice = plan;
        if (seedEntryApproved && plan.netProductionVerified() && PlanRetention.preview(plan) &&
                (refillChoice == null || refillChoice.alternatives().isEmpty() || alternativesApproved(refillChoice)) &&
                expandMissing(plan)) {
            missingExpansion.optimizeSeeds();
            return true;
        }
        // Compare prices once, on entry. Neither a stop handler nor
        // a publication callback may start another inventory walk.
        if (seedEntryApproved && missingPreview && PlanRetention.preview(plan) &&
                positiveRefillVerified != null && refillChoice == positiveRefillVerified &&
                refillChoice.alternatives().isEmpty() &&
                samePayment(plan.missingExact(), refillChoice.missingExact()) &&
                samePayment(plan.initialExact(), refillChoice.initialExact()) &&
                (refillChoice.seeds().isEmpty() || samePayment(plan.seeds(), refillChoice.seeds())))
            seedReceipt = plan;
        seedOptimization = new SeedPortfolio<>(compiler, plan, stock, requiredSeeds, external, Set.of(), forceCraft,
                budget, verifying);
        seedOptimization.publishTo(this::publishSeedWinner);
        sourceStep = SourceStep.SEEDS;
        return true;
    }

    private boolean retryWithTargetSeed() {
        if (graphMode != GraphMode.FULL || triedTargetSeedConsumption || !forceCraft || external.contains(target) ||
                graph == null || !GraphSolve.canUseOpening(graph, target, stock, requiredSeeds, preserve))
            return false;
        // Retain the original net-production attempt, including its bootstrap,
        // before trying a smaller productive cycle that consumes a target seed.
        // Otherwise a cheaper but unprovable gross-output candidate can hide a
        // perfectly executable net-output plan using exactly the same sources.
        triedTargetSeedConsumption = true;
        budget.note("region_solve", "retry_with_target_seed; same_sources");
        solving = GraphSolve.selected(compiler, graph, order, stock, preserve, catalystPolicy, true, budget, started);
        sourceStep = SourceStep.REGIONS;
        return true;
    }

    private void afterSolve() {
        if (captureExcludesStock() && !candidate.status().executable()) {
            beginMissingPreview();
            return;
        }
        // A proved original-stock cut survives an inconclusive region.
        // Do not repeat other stock-only branches before trying a bill.
        if (completeDomain() && missingPreview && Boolean.TRUE.equals(quantityBlocked) &&
                latest().plan() == null &&
                verified == null && positiveRefillVerified == null && best == null &&
                candidate.status().unresolved() && candidate.missingExact().isEmpty()) {
            beginMissingPreview();
            return;
        }
        requestSourcePayment();
        if (!candidate.status().executable() && !countDemandTried && graph != null && !inventoryBlocked() &&
                budget.algorithmEnabled(Service.PROJECTION.id) &&
                graphMode == GraphMode.FULL && graph.regions().stream().anyMatch(GraphCompiler.Region::cyclic)) {
            countDemandTried = true;
            countDemand = new CountProposals<>(compiler, target, amount, stock, external, null, requiredSeeds,
                    Set.of(), preserve, forceCraft, !stock.isEmpty() && !cyclicStockTried, budget, started);
        }
        if (!candidate.status().executable() && canStartQuantity()) {
            beginQuantity(compiler);
            sourceStep = SourceStep.QUANTITIES;
            return;
        }
        if (!candidate.status().executable() && !candidate.missingExact().isEmpty()) {
            if (Boolean.TRUE.equals(quantityBlocked)) {
                // Proof completion does not rank source words. Compare this
                // bill with the retained one before verifying/publishing it.
                beginMissingPreview();
                return;
            }
            if (stockBlocked == null) {
                // Check every allowed source before spending search on seed
                // bootstrapping. Failure in this optimistic model is a proof;
                // an arbitrary failed ordering or exhausted budget is not.
                missingAnalysis = new MissingStockAnalysis<>(compiler, target, stock, external,
                        requiredSeeds.keySet(), Set.of(), forceCraft, budget);
                sourceStep = SourceStep.STOCK_CLOSURE;
                return;
            }
            if (stockBlocked) {
                beginMissingPreview();
                return;
            }
            boolean cyclic = graphMode == GraphMode.FULL && graph.regions().stream().anyMatch(GraphCompiler.Region::cyclic);
            if (cyclic && !outputViewTried && budget.algorithmEnabled(SourceStep.OUTPUT_VIEW.id)) {
                // A chosen parallel-seed contract already has a bootstrap
                // path and an extra-copy cap. Preserve that path instead of
                // replacing its missing seed loan by an unrelated bulk plan.
                if (candidate.seeds().entrySet().stream().allMatch(e ->
                        external.contains(e.getKey()) || e.getValue() <= stock.getOrDefault(e.getKey(), 0L))) {
                    outputView = new GraphOutputView<>(compiler, graph, target, amount, stock, requiredSeeds, external,
                            Set.of(), preserve, forceCraft, catalystPolicy, budget, started);
                    sourceStep = SourceStep.OUTPUT_VIEW;
                    return;
                }
            }
            startupAfterSources(cyclic);
            return;
        }
        if (!candidate.status().executable() && candidate.missingExact().isEmpty()) requestStockView();
        sourceStep = SourceStep.STARTUP;
    }

    private void startupAfterSources(boolean cyclic) {
        requestStockView();
        // Ordinary DAG propagation already accounts for every selected
        // input. Recursing into missing leaves cannot improve that choice.
        if (cyclic) startBootstrap();
        sourceStep = SourceStep.STARTUP;
    }

    /** A conditional supply witness needs no negative inventory proof and
     * leaves the primary frontiers alive. A complete feasible word ends the
     * request just like any other verified primary witness. */
    private void requestSourcePayment() {
        if (catalystPolicy.parallelism() == 1) requestPayment(candidate);
    }

    private void requestPayment(GraphPlan<K> shortage) {
        if (!shortage.status().executable() && !shortage.missingExact().isEmpty()) requestPayment();
    }

    private void requestPayment() {
        if (earlyPayment != EarlyPayment.UNREQUESTED || !missingPreview || positiveRefillVerified != null ||
                !budget.algorithmEnabled(Service.RECEIPT.id) || missingExpansion != null) return;
        earlyPayment = EarlyPayment.READY;
    }

    private void stepPositiveRefill() {
        String previous = budget.failureDetail();
        try {
            // Charge the initial stock and reserve scan to this ticket.
            // A sibling may have closed the request before its first turn.
            if (positiveRefill == null) {
                positiveRefill = CountPayments.fromRequest(compiler, target, amount, stock, external,
                        requiredSeeds, Set.of(), preserve, forceCraft, budget).exploreAllocations(expandAllocations);
            }
            if (completeDomain() && outcomes.latest().status().originalInfeasible()) positiveRefill.originalBlocked();
            boolean done = positiveRefill.step();
            var proposal = offered(positiveRefill.result());
            if (!done && (proposal == null || !proposal.netProductionVerified())) return;
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningStatus.Stop.MEMORY_LIMIT) throw limit;
        } finally {
            budget.failureDetail(previous);
        }
        retirePositiveRefill();
    }

    /** A child may already have published before its optional cleanup,
     * ranking or diagnostics stop. Retain its checked invoice at a limit. */
    private void retirePositiveRefill() {
        earlyPayment = EarlyPayment.RETIRED;
        if (positiveRefill != null) {
            var proposal = offered(positiveRefill.result());
            if (proposal != null && proposal.netProductionVerified())
                retainPositiveRefill(proposal);
        }
        if (positiveRefill != null && positiveRefill != positiveRefillRetained) positiveRefill.close();
        positiveRefill = null;
    }

    private void retainPositiveRefill(GraphPlan<K> normalized) {
        var previous = positiveRefillVerified;
        positiveRefillVerified = GraphPlan.ownedRefill(normalized, normalized.steps(), normalized.recipes(),
                normalized.initialExact(), normalized.missingExact(), normalized.status().conditional(), budget.nodes())
                .withMissingSourcesFrom(normalized).withAlternatives(normalized.alternatives());
        budget.inherit(positiveRefillVerified, normalized);
        positiveOptionsApproved = alternativesApproved(normalized) ||
                positiveRefill != null && positiveRefill.checkedOptions(normalized) ? positiveRefillVerified : null;
        if (refillChoice == null || refillChoice == previous) {
            refillChoice = positiveRefillVerified;
            inheritApproval();
        } else {
            // Another paid frontier can already own the retained archive.
            retainVerifiedSupply(positiveRefillVerified);
        }
        // Keep physical storage charged alongside the normalized output maps.
        if (positiveRefill != null) positiveRefillRetained = positiveRefill;
        admitBill(positiveRefillVerified);
        budget.note("positive_refill", normalized.status().executable() ? "verified_feasible_witness" : "conditional_manufacturing_witness");
        if (normalized.status().executable()) {
            result = verified != null && verified.status().executable() && productionApproved(verified) ? verified : positiveRefillVerified;
            approve(result);
            sourceStep = SourceStep.DELIVER;
            budget.phase(PlanningBudget.Phase.COMPLETE);
        }
    }

    private void stepCountDemand() {
        if (!countDemand.step()) return;
        GraphPlan<K> proposal = offered(countDemand.result());
        countDemand.close(); countDemand = null;
        if (proposal != null) {
            beginVerifiedProposal(proposal, PlanningBudget.CandidateOrigin.INTEGER_COUNTS);
        }
    }

    // Stock projection is useful when the selected sources still leave a
    // live stock question. It should not rescan the count closure, or run
    // ahead of a cheaper direct cover or material impossibility check.
    private void requestStockView() {
        if (!stockViewTried && !stock.isEmpty() && budget.algorithmEnabled(Service.STOCK_VIEW.id) &&
                GraphStockViewPortfolio.enabled(budget)) stockViewDelayed = true;
    }

    private boolean startStockView() {
        if (stockViewTried || stock.isEmpty() || Boolean.TRUE.equals(quantityBlocked) || Boolean.TRUE.equals(stockBlocked)) return false;
        if (needsMultipleSources) {
            stockViewDelayed = false;
            stockViewTried = true;
            budget.note("stock_view", "target_requires_multiple_producers");
            return false;
        }
        stockViewDelayed = false;
        stockViewTried = true;
        try (var costs = budget.trace(PlanningCostTrace.Origin.STOCK_VIEW, PlanningCostTrace.Stage.PREPARE)) {
            stockView = new GraphStockViewPortfolio<>(compiler, target, amount, stock, external, requiredSeeds,
                    Set.of(), preserve, forceCraft, catalystPolicy, budget, started);
            stockView.forward(outcomes, publicationScope());
        }
        return true;
    }


    private void discardQuantityAnalysis() {
        closeActivation();
        if (quantities != null) quantities.discard();
        quantities = null;
        quantityDeferred = false;
    }

    private void releaseSourceFold() {
        if (sourceFold == null) return;
        budget.release(sourceFold.bytes());
        sourceFold = null;
    }

    private PlanVerification<K> verifyWithAssembly(GraphPlan<K> funded) {
        if (stockAssembly != null && stockAssembly.plan == funded)
            return new PlanVerification<>(funded, budget, stockAssembly);
        if (opening != null && opening.owns(funded))
            return new PlanVerification<>(funded, budget, opening.assembly());
        if (activationAssembly != null && activationAssembly.plan == funded)
            return new PlanVerification<>(funded, budget, activationAssembly);
        if (sourceFold != null && sourceFold.word() == funded.steps())
            return sourceFold.verify(funded, budget);
        return supplyFold == null ? PlanVerification.delivery(funded, budget, forceCraft) : supplyFold.verify(funded, budget);
    }

    private void verifyMissing() {
        verifying = verifyWithAssembly(best.fundedForVerification());
        sourceStep = SourceStep.VERIFY_BILL;
    }

    // The primary price and the alternative target loan have separate
    // witnesses. Refining the loan as if it were a missing consumable
    // would reopen both objectives. Never transfer either proof.
    private boolean settledSeedTrade(GraphPlan<K> plan) {
        var loan = plan.seedOptimality();
        return seedEntryApproved && !plan.status().executable() && productionApproved(plan)
                && refillChoice != null && PlanRetention.sameWitness(returnMinimum, refillChoice)
                && refillChoice.netProductionVerified() && plan.missingExact().size() == 1
                && plan.missingExact().containsKey(target) && plan.seeds().containsKey(target)
                && BigInteger.valueOf(plan.seeds().get(target)).compareTo(plan.missingExact().get(target)) >= 0
                && loan != null && loan.cardinalityProven() && loan.quantitiesParetoProven();
    }

    private void inheritApproval() {
        if (missingExpansion != null && refillChoice != null &&
                (refillChoice.alternatives().isEmpty() || alternativesApproved(refillChoice)))
            missingExpansion.inherit(refillChoice);
    }

    private boolean expandMissing(GraphPlan<K> plan) {
        if (!missingPreview) return false;
        boolean priced = verifiedMinimum(terminalMinimum, plan);
        boolean minimum = priced || verifiedMinimum(returnMinimum, plan) || settledSeedTrade(plan);
        if (!CountPayments.needed(compiler, plan) && (!minimum || priced)) return false;
        // An exact price bound is guidance on further improvements. Ownership
        // of a verified receipt does not depend on how the bound was found.
        var known = verifying != null ? verifying.checkedFold(plan) : null;
        if (verifying != null) { verifying.close(); verifying = null; }
        refillBoundaryPending = !minimum;
        missingExpansion = new CountPayments<>(compiler, plan, stock, external, Set.of(), forceCraft, false, budget)
                .requestedSeeds(requiredSeeds).exploreAllocations(expandAllocations).publishTo(this::publishExpansion);
        if (minimum) missingExpansion.atMinimum();

        if (productionApproved(plan) && (plan.alternatives().isEmpty() || alternativesApproved(plan)))
            missingExpansion.retainUnchanged(completeDomain() && outcomes.latest().status().originalInfeasible());
        if (known != null) missingExpansion.reuseSuffix(plan, known);
        inheritApproval();
        budget.note("missing_expansion", "start; verified_program_retained; initial_keys=" + plan.missingExact().size());
        sourceStep = SourceStep.PAYMENTS;
        return true;
    }

    // The graph coordinator must still collect an already completed wave.
    // Only the outermost waiting owner needs an independent notification.
    private PlanningWave pendingWave() {
        if (preparation != null) return preparation;
        var pending = programs == null ? null : programs.pendingWave();
        if (pending == null && disjoint != null) pending = disjoint.pendingWave();
        if (pending == null && countSearch != null) pending = countSearch.pendingWave();
        if (pending != null || compiling == null) return pending;
        var edges = compiling.pendingWave();
        // A parked source owns its own settled receipt until it runs again.
        return edges != null && (sourceStep == SourceStep.COMPILE || !edges.isDone()) ? edges : null;
    }

    @Override
    public CompletableFuture<?> waitingFor() {
        return PlanningWave.observe(pendingWave());
    }

    @Override
    public GraphPlan<K> result() {
        if (published != null && result == published) return published;
        if (result == null || deliveryReview != null || refillPublication != null || selection != null || display != null || needsProductionProof(result) &&
                (!productionApproved(result) || !result.alternatives().isEmpty() && !alternativesApproved(result)))
            throw new IllegalStateException("Search is incomplete");
        return publish(publishDomainResult(result));
    }

    private GraphPlan<K> publish(GraphPlan<K> answer) {
        if (originalProofComplete()) outcomes.proveOriginal();
        if (programs != null) answer = programs.retained(answer);
        result = published = outcomes.settle(answer, stoppedBy, completeDomain() ?
                PlanningStatus.Model.COMPLETE : PlanningStatus.Model.RESTRICTED);
        return published;
    }

    // Infeasibility under the original inventory is request-wide. The
    // seed explanation and any optimality bounds belong to this word.
    private GraphPlan<K> provenBill(GraphPlan<K> plan) {
        return metadata(plan, plan.reportedInDomain(plan.status().proven(), budget.nodes(), plan.planningNanos()));
    }

    private GraphPlan<K> publishDomainResult(GraphPlan<K> plan) {
        if (!missingPreview && PlanRetention.preview(plan)) {
            var status = originalProofComplete() ? PlanningStatus.infeasible() :
                    PlanningStatus.unresolved(outcomes.latest().status().model());
            return emptyResult(status);
        }
        if (PlanRetention.preview(plan) && originalProofComplete()) {
            if (plan.status().conditionalPreview()) {
                budget.failureDetail("PROVEN_INFEASIBLE: captured inventory cannot fulfill order; verified refill retained");
                plan = provenBill(plan);
            }
            if (plan.alternatives().isEmpty()) return plan;
            var view = ReceiptOptions.proven(plan.alternatives());
            return metadata(plan, plan.alternativesCompared() ? plan.comparedAlternatives(view) : plan.withAlternatives(view));
        }
        if (graphMode != GraphMode.ACYCLIC) {
            if (!PlanRetention.preview(plan)) return plan;
            if (inventoryBlocked() || plan.status().conditionalPreview() && plan.alternatives().isEmpty()) return plan;
            var priced = plan.reportedInDomain(plan.status().conditional(), plan.searchNodes(), plan.planningNanos());
            var view = ReceiptOptions.conditional(plan.alternatives());
            return metadata(plan, plan.alternativesCompared() ? priced.comparedAlternatives(view) : priced.withAlternatives(view));
        }
        if (budget.failureDetail().startsWith("PROVEN_INFEASIBLE:"))
            budget.failureDetail("RESTRICTED_PROOF_NOT_TRANSFERRED: ACYCLIC recipe domain");
        // Publication must erase every restricted proof, including those
        // attached to alternatives. Source labels are optional UI data.
        return metadata(plan, plan.restrictedArchive());
    }

    @Override
    public GraphPlan<K> limited(PlanningBudget.Exhausted limit) {
        if (published != null && result == published) return published;
        if (!registeredSearch.get()) throw new IllegalStateException("Closed graph planning work");
        budget.checkCancellation();
        stoppedBy = limit.limit();
        // A limit can arrive at slice entry or in a competing task before
        // driveSearch resumes. Settle the paid observation at the common exit.
        var review = validation;
        boolean retained = review != null && review.plan.status().executable() && productionApproved(review.plan) &&
                PlanRetention.sameWitness(review.plan, latest().plan());
        finishObservation(retained ? PlanningBudget.CandidateOutcome.ACCEPTED : PlanningBudget.CandidateOutcome.INCONCLUSIVE);
        var answer = interrupted(PlanningStatus.stopped(limit.limit()));
        if (retained && answer.status().executable()) budget.failureDetail(review.previousFailure);
        return answer;
    }

    private GraphPlan<K> approvedPrefix(GraphPlan<K> plan) {
        // The two sources of a merge may be at different validation stages.
        // Apply each scope check before joining either list.
        if (deliveryReview != null && PlanRetention.sameWitness(deliveryReview.prefix(), plan))
            return metadata(plan, plan.withAlternatives(deliveryReview.prefix().alternatives()));
        if (needsProductionProof(plan) && !plan.alternatives().isEmpty() && !alternativesApproved(plan))
            return metadata(plan, plan.withAlternatives(List.of()));
        return plan;
    }

    private GraphPlan<K> interrupted(PlanningStatus reason) {
        return interrupted(reason, null);
    }

    private GraphPlan<K> interrupted(PlanningStatus reason, RuntimeException fault) {
        if (quantities != null && quantities.paired() && !PlanningWave.inFlight(preparation)) quantities.collect();
        if (quantityDeferred && quantities != null && quantities.completed() && quantities.blocked())
            blockInventory();
        if (fault != null) stoppedBy = PlanningStatus.Stop.FAILED;
        else if (reason.stop() != PlanningStatus.Stop.COMPLETED) stoppedBy = reason.stop();
        // No second merge or verification on a stopped account. The edited
        // primary and all options were paid before the comparison began.
        var edited = programs == null ? null : programs.pendingArchive();
        if (edited != null) return publish(publishDomainResult(edited));
        if (selection != null) {
            selectDisplay();
            return result();
        }
        if (display != null) {
            collectDisplay();
            return result();
        }
        // Read-only harvesting of an already completed normalization does not
        // continue search or spend another work unit after the owner limit.
        retirePositiveRefill();
        var retained = limitedInDomain(reason);
        if (needsProductionProof(retained) && !productionApproved(retained)) {
            // An exhausted account cannot finish a new physical manufacturing
            // proof. Retain only the incumbent whose full request was checked.
            if (verified != null && productionApproved(verified) && refillBoundaryReady(verified)) retained = verified;
            else if (inventoryBlocked()) retained = withoutMissingPreview("production proof interrupted");
            else if (deliveryReview != null && graphMode == GraphMode.ACYCLIC)
                retained = failure(PlanningStatus.unresolved(PlanningStatus.Model.INCOMPLETE));
            else retained = failure(reason);
        }
        retained = approvedPrefix(retainWitness(retained));
        var reviewed = refillPublication == null ? null : refillPublication.reviewedPrefix(retained);
        if (reviewed != null) {
            retained = productionVerified = alternativesVerified = reviewed;
        } else if (refillChoice != null && !retained.status().executable() && retained.status().proof() != PlanningStatus.Proof.INFEASIBLE &&
                (PlanRetention.preview(retained) || conditionalRefillMayReplace(retained))) {
            var saved = approvedPrefix(refillChoice);
            // These receipts belong to one request, unlike comparisons
            // between catalyst policies or unapproved trial proposals.
            if (!PlanRetention.preview(retained)) retained = saved;
            else if (PlanRetention.sameWitness(retained, latest().plan())) retained = combineBills(retained, saved);
            else retained = combineBills(saved, retained);
            productionVerified = retained;
        }
        var answer = publishDomainResult(retained);
        if (fault != null && !PlanRetention.conclusive(answer) && latest().plan() == null) throw fault;
        publish(answer);
        closeRefillPublication();
        abandonFinalProduction();
        return published;
    }

    private void abandonFinalProduction() {
        if (deliveryReview != null) deliveryReview.close();
        deliveryReview = null;
    }

    /** Same admission set as beginVerifiedProposal. These children already
     * checked the physical word against the original request. Never take
     * tentative source orders, raw count vectors or stock-view guesses. */
    private GraphPlan<K> paidChild() {
        GraphPlan<K> answer;
        if (reuseVerification != null && (answer = reuseVerification.result()) != null) return answer;
        if (stockView != null && (answer = stockView.verifiedSupport()) != null) return answer;
        if (allocating != null && (answer = allocating.verifiedResult()) != null) return answer;
        if (outputView != null && (answer = outputView.result()) != null) return answer;
        if (countDemand != null && (answer = countDemand.result()) != null && answer.status().executable()) return answer;
        if (opening != null && opening.stockExhausted() && (answer = opening.proposal()) != null && !answer.status().executable())
            receiveShortage(answer, opening.assembly(), opening.outcome() == GraphOpening.Outcome.VERIFIED_PERIOD);
        if (balance != null && (answer = balance.result()) != null) {
            if (answer.status().executable()) return answer;
            receiveShortage(answer, balance.assembly(), false);
        }
        if (series != null && (answer = series.result()) != null) {
            if (answer.status().executable()) return answer;
            if (series.minimumShortfall()) receiveShortage(answer, series.assembly(), series.hasReturns());
            else collectSeriesBill();
        }
        return null;
    }

    private GraphPlan<K> limitedInDomain(PlanningStatus reason) {
        // A completed, verified refill is just as stable at the publication
        // boundary as a completed feasible plan. Do not replace it with an
        // empty failure when the owner reaches its limit before harvesting it.
        if (result != null) return result;
        if (verified == null || !verified.status().executable()) {
            var paid = paidChild();
            if (paid != null) return approve(paid);
        }
        if (missingExpansion != null) {
            GraphPlan<K> completed = offered(missingExpansion.result());
            if (completed == null && productionApproved(verified) && missingExpansion.retainsTerminal(verified))
                completed = terminalBill(verified);
            if (completed != null && completed.netProductionVerified()) productionVerified = completed;
            if (completed != null && missingExpansion.checkedOptions(completed)) alternativesVerified = completed;
            // The witness is funded, but its displayed supply boundary has not
            // completed expansion. Do not publish a truncated intermediate bill.
            missingExpansion.close();
            missingExpansion = null;
            if (completed != null) { refillBoundaryPending = false; return result = completed; }
            return incompleteMissingExpansion(reason);
        }
        if (seedOptimization != null) {
            GraphPlan<K> retained = takeSeedWinner();
            discardQuantityAnalysis();
            // The startup bill was admitted before seed search; only its
            // optional boundary annotation remains. Do not call it terminal.
            if (missingPreview && verifiedMinimum(returnMinimum, retained)) return retained;
            if (missingPreview && CountPrefix.hasProducibleMissing(compiler, retained)) {
                return incompleteMissingExpansion(reason);
            }
            return missingPreview ? terminalBill(retained) : retained;
        }
        if (supplySearch != null) collectSupplyResult();
        if (countSearch != null) {
            GraphPlan<K> counted = offered(countSearch.result());
            if (counted != null) approve(counted);
            // A completed root proof can be harvested alongside a sibling that
            // exhausted the order budget. Retain that conclusion just as we
            // retain an already verified witness; optional recovery views never
            // enter this original-domain countSearch slot.
            if (countSearch.infeasible()) blockInventory();
            countSearch.close();
        }
        discardQuantityAnalysis();
        if (verified != null && refillBoundaryReady(verified)) return verified;
        if (inventoryBlocked()) return missingPreview ? withoutMissingPreview("preview stopped by " + reason)
                : failure(PlanningStatus.infeasible());
        return failure(reason);
    }

    private GraphPlan<K> incompleteMissingExpansion(PlanningStatus reason) {
        refillBoundaryPending = true;
        String detail = "MISSING_EXPANSION_INCOMPLETE: " + reason;
        // Only this original-domain proof slot can establish infeasibility.
        // A funded suffix, rank refusal or failed restricted view cannot.
        if (inventoryBlocked()) return withoutMissingPreview(detail);
        budget.failureDetail(detail);
        return failure(reason);
    }

    private GraphPlan<K> failure(PlanningStatus reason) {
        if (countSearch != null) countSearch.close();
        discardQuantityAnalysis();
        if (reason.unresolved() && inventoryBlocked()) {
            reason = PlanningStatus.infeasible();
            inventoryFailure("inventory blocked; no verified preview");
        } else if (reason.unresolved() && sources.truncated()) {
            budget.failureDetail("candidate_frontier=truncated; remaining strategies exhausted");
            reason = PlanningStatus.stopped(PlanningStatus.Stop.SEARCH_LIMIT);
        }
        budget.note("planning_result", reason + "; source_step=" + sourceStep + "; choices=" + sources.visited() + "; pending=" + sources.queued() +
                "; allocation_tried=" + allocationAttempted + "; counts_tried=" + countAttempted);
        return emptyResult(reason);
    }

    // Publication can run after cleanup and must not re-enter frontier disposal.
    private GraphPlan<K> emptyResult(PlanningStatus reason) {
        return new GraphPlan<>(target, amount, preserve, new PlanStep.Sequence(List.of()), Map.of(), Map.of(), Map.of(), Map.of(),
                reason, budget.nodes(), System.nanoTime() - started);
    }

    @Override
    public void close() {
        if (PlanningWave.inFlight(preparation)) {
            PlanningWave.releaseAfter(preparation, this::close);
            return;
        }
        outcomes.retire();
        if (dispatch != null) dispatch.queue.finish();
        receiptOwner = null;
        if (programs != null) { programs.close(); programs = null; }
        closeExchange();
        if (countDemand != null) countDemand.close();
        countDemand = null;
        try (var costs = budget.trace(PlanningCostTrace.Origin.COORDINATOR, PlanningCostTrace.Stage.CLEANUP)) {
            closeMeasured();
        }
    }

    private void closeMeasured() {
        if (sourceBill != null) { sourceBill.reset(); sourceBill = null; }
        dropSupply();
        closeStockSupply();
        closeOpening();
        if (supplySearch != null) { supplySearch.close(); supplySearch = null; }
        releaseSourceFold();
        budget.release(supplyBytes); supplyBytes = 0; supplyFold = null;
        if (seriesBills != null) { seriesBills.close(); seriesBills = null; }
        if (series != null) { series.close(); series = null; }
        mandatoryShipment = null;
        if (balance != null) { balance.close(); balance = null; }
        if (prices != null) { prices.close(); prices = null; }
        if (display != null) { display.close(); display = null; }
        if (refillView != null) { refillView.close(); refillView = null; }
        discardFlowReplay();
        closeRefillPublication();
        previewSelection = null;
        closeCoproducts();
        abandonFinalProduction();
        dropReplay();
        if (domainCompilation != null) domainCompilation.close();
        domainCompilation = null;
        if (registeredSearch.compareAndSet(true, false)) searchOwner.searchClosed();
        finishObservation(PlanningBudget.CandidateOutcome.ABANDONED);
        budget.release(graphMemory);
        graphMemory = 0;
        graph = null;
        sourceLookup = checkedChoices = null;
        sources.close();
        if (compiling != null) compiling.close();
        compiling = null;
        releaseWaves();
        if (solving != null) solving.close();
        solving = null;
        if (stockView != null) stockView.close();
        stockView = null;
        if (outputView != null) outputView.close();
        outputView = null;
        if (missingAnalysis != null) missingAnalysis.close();
        missingAnalysis = null;
        budget.release(paidWitnessMemory); paidWitnessMemory = 0;
        if (positiveRefill != null) positiveRefill.close();
        positiveRefill = null;
        if (positiveRefillRetained != null) positiveRefillRetained.close();
        positiveRefillRetained = null;
        if (missingExpansion != null) missingExpansion.close();
        missingExpansion = null;
        if (countSearch != null) countSearch.close();
        countSearch = null;
        if (allocating != null) allocating.discard();
        allocating = null;
        closeBootstrap();
        if (verifying != null) verifying.close();
        verifying = null;
        discardQuantityAnalysis();
        if (explaining != null) explaining.close();
        explaining = null;
        if (orderModel != null) orderModel.close();
        orderModel = null;
        if (proofs != null) proofs.close();
        proofs = null;
        if (seedOptimization != null) seedOptimization.close();
        seedOptimization = null;
    }

    /** A failed bounded sequence search does not by itself prove missing stock. */
    private boolean singleSourceBill(GraphPlan<K> plan) {
        if (plan.missingExact().isEmpty() || graph == null) return false;
        for (K key : graph.selected().keySet())
            if (compiler.producers(key).size() > 1) return false;
        // Unique DAG and single-recipe regions have exact quantity propagation.
        if (graph.regions().stream().allMatch(region -> !region.cyclic() || region.recipes().size() == 1)) return true;
        for (var region : graph.regions()) {
            if (!region.cyclic()) continue;
            Set<K> internal = new HashSet<>();
            region.recipes().forEach(recipe -> internal.addAll(recipe.outputs().keySet()));
            boolean needed = internal.stream().anyMatch(plan.missing()::containsKey);
            boolean canStart = region.recipes().stream().anyMatch(recipe -> recipe.inputs().entrySet().stream()
                    .filter(input -> internal.contains(input.getKey()))
                    .allMatch(input -> external.contains(input.getKey()) || stock.getOrDefault(input.getKey(), 0L) >= input.getValue()));
            // Every recipe requires an unavailable internal input, and each such
            // input has only its selected producer: no internal first step exists.
            if (needed && !canStart) return true;
        }
        return false;
    }
}
