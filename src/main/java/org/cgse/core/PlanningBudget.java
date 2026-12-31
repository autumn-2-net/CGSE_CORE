// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.function.LongSupplier;

/** One request's cumulative limits; a work slice never creates another budget. */
public final class PlanningBudget {

    // Sixteen ticks per existing work unit. Small literal inspections need not
    // cost as much as big-integer elimination. Integer ticks keep scheduling
    // reproducible; wall time, cancellation and memory remain independent caps.
    static final int WORK_SCALE = 16;

    enum Operation {

        SCAN(4),
        INTEGER(8),
        RATIONAL(64);

        final int ticks;

        Operation(int ticks) {
            this.ticks = ticks;
        }
    }

    public enum Limit {
        TIMEOUT,
        SEARCH_LIMIT,
        MEMORY_LIMIT,
        GRAPH_LIMIT,
        QUEUE_LIMIT
    }

    /** Identifies where admission failed without changing the resource limit. */
    public enum LimitSite { OTHER, CATALOG_VARIANTS, LOCAL_EXPANSION, GLOBAL_EXPANSION, GLOBAL_MEMORY }

    public enum Phase {
        QUEUED,
        SNAPSHOT,
        BUILD,
        ANALYSE,
        SOLVE,
        VERIFY,
        COMPLETE
    }

    /** Origin of an execution witness submitted to the outer plan validator. */
    public enum CandidateOrigin {
        SOURCE_GRAPH, BOOTSTRAP, STOCK_VIEW, SUPPORT_NEIGHBORHOOD, ALLOCATION, INTEGER_COUNTS, STOCK_WITNESS, PLAN_REUSE
    }

    public enum CandidateOutcome { ACCEPTED, REJECTED, INCONCLUSIVE, ABANDONED, INVALID }

    private final long timeoutNanos;
    private boolean acyclicUnitFlow = true;
    private java.util.Set<String> disabledAlgorithms = java.util.Set.of();

    /** Ablate optional searches on a fresh order. Required validation is unconditional. */
    public PlanningBudget disableAlgorithms(java.util.Set<String> names) {
        if (started.get() != Long.MIN_VALUE) throw new IllegalStateException("Order already started");
        disabledAlgorithms = java.util.Set.copyOf(names);
        return this;
    }

    boolean algorithmEnabled(String id) { return !disabledAlgorithms.contains(id); }

    boolean tracingAlgorithms() { return algorithmTrace != null; }

    String currentAlgorithmName() {
        var scope = currentAlgorithm();
        return scope == null ? null : scope.name();
    }

    void attribute(Object candidate) {
        if (algorithmTrace != null) algorithmTrace.attribute(candidate, (AlgorithmTrace.Probe) null);
    }

    void produced(Object vector, AnytimeQueue.Ticket service) {
        if (algorithmTrace != null) algorithmTrace.produced(vector, service == null ? null : service.probe());
    }

    void attribute(Object candidate, AnytimeQueue.Ticket service) {
        if (algorithmTrace != null && service != null && service.probe() != null)
            algorithmTrace.attribute(candidate, service.probe());
    }

    boolean hasSource(Object candidate) { return sourceOf(candidate) != null; }

    void attribute(Object candidate, String algorithm) {
        if (algorithmTrace != null) algorithmTrace.attribute(candidate, algorithm);
    }

    void inherit(Object to, Object from) {
        if (algorithmTrace != null) algorithmTrace.inherit(to, from);
    }

    String sourceOf(Object candidate) {
        return algorithmTrace == null ? null : algorithmTrace.source(candidate);
    }

    AlgorithmTrace.Scope algorithm(String id) {
        return algorithmTrace == null ? null : algorithmTrace.enter(id);
    }

    void algorithmEvent(AlgorithmEvent event) {
        if (algorithmTrace != null) algorithmTrace.event(event);
    }

    private volatile AlgorithmTrace algorithmTrace;

    AlgorithmTrace traceAlgorithms() { return algorithmTrace; }

    void publication(long channel, PlanningSnapshot<?> snapshot, boolean improved, boolean proof) {
        if (algorithmTrace != null && workerWork().projections == 0)
            algorithmTrace.publication(channel, snapshot, improved, proof);
    }
    private java.util.function.BiPredicate<Object, Object> compatibleUnits =
            (left, right) -> left instanceof String && right instanceof String;
    private volatile boolean attemptStopped, retiring;
    // Independent ledgers for this request still have a single scheduler owner.
    private Object requestIdentity = new Object();
    private volatile Limit lastObservedLimit;
    private volatile LimitEvent lastLimit;
    private final WorkLedger searchLedger, compilationLedger;
    private final long maxCachePreparationTicks;
    private final WorkspaceLedger workspace;
    private final BooleanSupplier cancelled;
    private final LongSupplier clock;
    private final long submitted;
    private final AtomicLong started = new AtomicLong(Long.MIN_VALUE);
    // Optional retention has its own small request-wide account. It must never
    // consume search/compilation slices or abort an order when this cap is full.
    static final long CACHE_PREPARATION_WORK = 8192;
    private long cachePreparationTicks;
    private final AtomicLong cacheAccessTicks = new AtomicLong();
    private final AtomicLong refillVisits = new AtomicLong();
    private final WorkerWork.Registry workers = new WorkerWork.Registry();
    private volatile boolean countThreadWork;

    private WorkerWork workerWork() { return workers.current(); }

    private final AtomicBoolean cancelRequested = new AtomicBoolean();
    private volatile Runnable cancelListener;
    private volatile PlanningBudget sponsor;
    private final AtomicBoolean linkedFlowClaimed = new AtomicBoolean();
    private volatile Phase phase = Phase.QUEUED;
    private volatile String failureDetail = "";
    private final Deque<String> diagnostics = new ArrayDeque<>();
    private volatile PlanningTelemetry telemetry;
    private volatile PlanningCostTrace costTrace;
    private volatile CountProof.Journal proofJournal;

    /** Optional bounded certificate export; normal planning does not allocate proof archives. */
    public void proofJournal(CountProof.Journal journal) {
        proofJournal = journal;
    }

    CountProof.Journal proofJournal() {
        var journal = proofJournal;
        return journal != null && workerWork().projections == 0 ? journal : null;
    }

    /** Synchronous counterfactual evaluation. Share work, time and memory,
     * but neither export local proofs nor reclaim the parent's search state.
     * Re-enter on the executing worker for each visit. */
    static final class Projection implements AutoCloseable {
        private final WorkerWork worker;
        private final Parked parked;
        private final Retained retained;

        private Projection(WorkerWork worker) {
            this.worker = worker;
            parked = worker.parked;
            retained = worker.retained;
            worker.parked = null;
            worker.retained = null;
            worker.projections++;
        }

        @Override public void close() {
            worker.projections--;
            worker.parked = parked;
            worker.retained = retained;
        }
    }

    Projection projection() { return new Projection(workerWork()); }

    /** Optional export only. A single snapshot is both checked and written,
     * even when a caller replaces the journal while an arm is suspended.
     * Certificate validation and admission of shared cuts stay outside. */
    void exportProof(Consumer<CountProof.Export> append) {
        var sink = proofJournal();
        if (sink == null) return;
        try {
            if (!tryProofScans(1) || !sink.hasExportSpace()) {
                sink.markIncomplete();
                return;
            }
            append.accept(new CountProof.Export(sink, this));
        } catch (RuntimeException failure) {
            sink.markIncomplete();
            PlanRetention.secondaryFailure(this, "proof_export", failure);
        }
    }

    // A full replay archive can hold at most this many logical list slots.
    // Charge failed preparations too. Replacing an archive or changing workers
    // cannot reset the allowance. This work only affects scheduling fairness.
    private long proofScans;

    boolean tryProofScans(long count) {
        if (count < 0) throw new IllegalArgumentException("Negative proof scan count");
        checkpoint();
        synchronized (this) {
            if (count > CountProof.MAX_EXPORT_SCANS - proofScans) return false;
            proofScans += count;
            if (countThreadWork) workerWork().auxiliaryTicks += count * Operation.SCAN.ticks;
            return true;
        }
    }

    /** Do not repeat speculative lot linking when lowering a captured order to fixed recipes. */
    boolean claimLinkedFlow() { return linkedFlowClaimed.compareAndSet(false, true); }

    public PlanningBudget(long milliseconds, long maxNodes, BooleanSupplier cancelled) {
        this(milliseconds, maxNodes, 64L << 20, cancelled, System::nanoTime);
    }

    public PlanningBudget(long milliseconds, long maxNodes, long maxBytes, BooleanSupplier cancelled, LongSupplier clock) {
        this(milliseconds, maxNodes, maxNodes, CACHE_PREPARATION_WORK, maxBytes, cancelled, clock);
    }

    /** Independent cumulative search, compilation and optional retention allowances. Zero disables retention. */
    public PlanningBudget(long milliseconds, long maxNodes, long maxCompilationNodes, long maxCachePreparationWork,
                          long maxBytes, BooleanSupplier cancelled, LongSupplier clock) {
        if (milliseconds < 0 || maxNodes <= 0 || maxCompilationNodes <= 0 || maxCachePreparationWork < 0 || maxBytes <= 0)
            throw new IllegalArgumentException("Invalid planning limits");
        this.timeoutNanos = Math.multiplyExact(milliseconds, 1_000_000L);
        searchLedger = new WorkLedger(maxNodes);
        compilationLedger = new WorkLedger(maxCompilationNodes);
        this.maxCachePreparationTicks = Math.min(maxCachePreparationWork, Long.MAX_VALUE / WORK_SCALE) * WORK_SCALE;
        workspace = new WorkspaceLedger(maxBytes);
        this.cancelled = cancelled;
        this.clock = clock;
        this.submitted = readClock();
    }

    /**
     * @deprecated The solver is selected by the model. Kept for hosts compiled
     * against the 0.5 constructor descriptor. Both arguments use the same pipeline.
     */
    @Deprecated
    public PlanningBudget(long milliseconds, long maxNodes, long maxCompilationNodes, long maxCachePreparationWork,
                          long maxBytes, BooleanSupplier cancelled, LongSupplier clock, boolean ignoredNext) {
        this(milliseconds, maxNodes, maxCompilationNodes, maxCachePreparationWork, maxBytes, cancelled, clock);
        // Older hosts use this descriptor to collect stage and candidate costs.
        enableMetrics();
    }

    /** Scale one allowance once, using the scheduler's admitted width. Every
     * branch continues to debit the same request-wide account at full cost. */
    public static long parallelWorkLimit(long base, int workers, boolean expanded) {
        if (base <= 0 || workers <= 0) throw new IllegalArgumentException("Invalid planning limits");
        if (!expanded || workers == 1) return base;
        return base > Long.MAX_VALUE / workers ? Long.MAX_VALUE : base * workers;
    }

    public void start() {
        if (started.get() == Long.MIN_VALUE) started.compareAndSet(Long.MIN_VALUE, readClock());
    }

    public void phase(Phase next) {
        if (next != Phase.QUEUED) start();
        if (telemetry != null) {
            WorkScope scope = workerWork().scope;
            if (scope != null && scope.current != next) {
                scope.flush();
                scope.current = next;
            }
        }
        phase = next;
    }

    public Phase phase() {
        return phase;
    }

    public void check() {
        chargeTicks(WORK_SCALE);
    }

    public void compilationCheck() {
        chargeTicks(WORK_SCALE, true);
    }

    int compilationScan() {
        chargeTicks(Operation.SCAN.ticks, true);
        return Operation.SCAN.ticks;
    }

    /** Optional cache preparation only; deduction, restoration and validation still use search work. */
    boolean tryCacheScan(int count) {
        return tryCacheOperations(Operation.SCAN, 0, count);
    }

    boolean tryCacheOperations(Operation operation, int bits, int count) {
        if (count < 0) throw new IllegalArgumentException("Negative operation count");
        int words = (int) Math.max(1, Math.min(32, (Math.max(0, bits) + 63L) / 64));
        long ticks = (long) count * operation.ticks * (operation == Operation.SCAN ? 1 : words);
        return tryCacheTicks(ticks);
    }

    /** Checking a saved copy for future use is retention, not a current-order deduction. */
    boolean tryCacheCharge(long units) {
        if (units < 0) throw new IllegalArgumentException("Negative work");
        return tryCacheTicks(units > Long.MAX_VALUE / WORK_SCALE ? Long.MAX_VALUE : units * WORK_SCALE);
    }

    /**
     * Optional cache preparation has an independent, refusal-only work cap.
     * A broken writer is a miss. A real stop still belongs to the caller:
     * an unfinished search must stop, an accepted witness can be delivered.
     */
    void prepareCache(String stage, Runnable write) {
        try {
            write.run();
        } catch (RuntimeException failure) {
            failedPreparation(stage, failure);
        }
    }

    void failedPreparation(String stage, RuntimeException failure) {
        cacheFailure(stage, "declined_cache_write", failure);
    }

    // Only the optional lookup can turn into a miss. Stops and invalid
    // outcome signals must still reach the owner of the running order.
    void failedLookup(String stage, RuntimeException failure) {
        cacheFailure(stage, "declined_cache_read", failure);
    }

    private void cacheFailure(String stage, String event, RuntimeException failure) {
        PlanRetention.checkStop(failure);
        note(stage, event + "; failure=" + failure.getClass().getName());
    }

    private boolean tryCacheTicks(long ticks) {
        checkpoint();
        synchronized (this) {
            if (ticks > maxCachePreparationTicks - cachePreparationTicks) return false;
            cachePreparationTicks += ticks;
            if (countThreadWork) workerWork().auxiliaryTicks += ticks;
            return true;
        }
    }

    /**
     * Lookup, exact key comparison, transfer and eviction of existing data.
     * Account on the request for diagnostics and on the current worker for
     * fairness, including when cache preparation is disabled. This is not a
     * grant to solve, transform the model or verify a proposed execution.
     */
    int cacheScan() {
        return (int) cacheScans(1);
    }

    long cacheScans(int count) {
        if (count < 0) throw new IllegalArgumentException("Negative cache scan count");
        checkpoint();
        return recordCacheScans(count);
    }

    /** How many scans can share this checkpoint, including a donated visit?
     * This sizes a primitive loop without assigning it to a work ledger.
     * Pay for mutations before writing. For a read-only cache probe call
     * recordCacheScans in finally with the number actually examined. */
    int scanBatch(int maximum) {
        if (maximum <= 0) throw new IllegalArgumentException("Empty scan batch");
        checkpoint();
        var worker = workerWork();
        var visit = worker.visit;
        var turn = worker.turn;
        int ticks = Operation.SCAN.ticks;
        if (turn == null && (visit == null || !visit.partition()))
            maximum = Math.min(maximum, WORK_SCALE / ticks);
        if (visit != null) {
            // A worker yields when less than one unit remains. The current
            // operation may be the final one funded by that unit.
            long left = Math.max(0, visit.donationTicks() - WORK_SCALE);
            maximum = (int) Math.min(maximum, 1 + left / ticks);
        }
        if (turn == null) return maximum;
        long room = turn.remainingService(worker.turnTicks());
        return (int) Math.min(maximum, 1 + Math.max(0, room - 1) / ticks);
    }

    long recordCacheScans(int count) {
        if (count < 0) throw new IllegalArgumentException("Negative cache scan count");
        long ticks = (long) count * Operation.SCAN.ticks;
        cacheAccessTicks.getAndAccumulate(ticks, (old, n) -> old > Long.MAX_VALUE - n ? Long.MAX_VALUE : old + n);
        if (countThreadWork) workerWork().auxiliaryTicks += ticks;
        return ticks;
    }

    /** The combined value rounds once. The two displayed components round individually. */
    public record CacheWork(long accessWork, long preparationWork, long managementWork) {}

    /** Always available, even with tracing disabled or optional preparation set to zero. */
    public synchronized CacheWork cacheWork() {
        long access = cacheAccessTicks.get();
        return new CacheWork(units(access), units(cachePreparationTicks), combinedUnits(access, cachePreparationTicks));
    }

    /** Reads and maintenance of existing entries, independent of preparation. */
    public long cacheAccessWork() { return units(cacheAccessTicks.get()); }

    /** Total cache service, including accepted optional preparation. Rounded once. */
    public synchronized long cacheManagementWork() {
        return combinedUnits(cacheAccessTicks.get(), cachePreparationTicks);
    }

    /** Independent retention work; excluded from search, compilation and continuation quotas. */
    public synchronized long cachePreparationWork() { return units(cachePreparationTicks); }

    /** Pay each source, edge or receipt visit once. The view is finite
     * and resumable. Its lifetime is bounded by its inputs, spare storage
     * and the normal deadline, not by an independent search grant. */
    void refillVisit() {
        checkpoint();
        refillVisits.incrementAndGet();
        if (countThreadWork) workerWork().annotations++;
    }

    /** Completed diagnostic visits, separate from search, compilation and cache preparation. */
    public long refillDiagnosticWork() { return refillVisits.get(); }

    synchronized long remainingCachePreparationTicks() {
        return maxCachePreparationTicks - cachePreparationTicks;
    }

    /** Whole work units still admissible; fractional retention and all workers share this balance. */
    synchronized long remainingCachePreparationWork() {
        return remainingCachePreparationTicks() / WORK_SCALE;
    }

    void compilationCharge(long units) {
        chargeTicks(toTicks(units), true);
    }

    /** Account bounded independent checker work without a second per-unit loop. */
    void charge(long units) {
        chargeTicks(toTicks(units));
    }

    private static long toTicks(long units) {
        if (units < 0) throw new IllegalArgumentException("Negative work");
        return units > Long.MAX_VALUE / WORK_SCALE ? Long.MAX_VALUE : units * WORK_SCALE;
    }

    /** Returns charged ticks so a local continuation uses the same cost model. */
    int operation(Operation operation, int bits) {
        int words = (int) Math.max(1, Math.min(32, (Math.max(0, bits) + 63L) / 64));
        int ticks = operation.ticks * (operation == Operation.SCAN ? 1 : words);
        chargeTicks(ticks);
        return ticks;
    }

    /** Same exact ticks as individual operations, for a bounded primitive loop.
     * Call before mutating its state; callers keep cancellation boundaries small. */
    long operations(Operation operation, int bits, int count) {
        if (count < 0) throw new IllegalArgumentException("Negative operation count");
        int words = (int) Math.max(1, Math.min(32, (Math.max(0, bits) + 63L) / 64));
        long ticks = (long) count * operation.ticks * (operation == Operation.SCAN ? 1 : words);
        chargeTicks(ticks);
        return ticks;
    }

    /** A small mixed loop pays for both sorts of operations at one checkpoint. */
    void wordOperations(int integers, int scans) {
        if ((integers | scans) < 0) throw new IllegalArgumentException("Negative operation count");
        chargeTicks((long) integers * Operation.INTEGER.ticks + (long) scans * Operation.SCAN.ticks);
    }

    private void chargeTicks(long ticks) {
        chargeTicks(ticks, false);
    }

    private void chargeTicks(long ticks, boolean compilation) {
        checkpoint();
        var ledger = compilation ? compilationLedger : searchLedger;
        var refusal = ledger.debit(ticks);
        accountCharge(refusal == null ? ticks : refusal.increment(), compilation, refusal != null);
        if (refusal != null) {
            if (algorithmTrace != null) {
                var scope = currentAlgorithm();
                if (scope != null) scope.refused(refusal.increment(), compilation);
            }
            throw exhausted(Limit.SEARCH_LIMIT, rejectionDetail(refusal.total(), compilation));
        }
    }

    long admittedTicks(boolean compilation) {
        return (compilation ? compilationLedger : searchLedger).admitted();
    }

    private String rejectionDetail(long total, boolean compilation) {
        long admitted = admittedTicks(compilation);
        String reason = total == Long.MAX_VALUE ?
                (compilation ? "compilation_work_accounting_overflow" : "work_accounting_overflow") :
                (compilation ? "compilation_work=" : "search_work=") + units(total) + "/" +
                        (compilation ? compilationLedger.units : searchLedger.units);
        return reason + "; admitted_ticks=" + admitted + "; refused_ticks=" + (total - admitted);
    }

    /** A queued partition has not started any work. Retire it before its
     * supplier mutates state on an already rejected ledger. Existing workers
     * still drain and their owner can harvest all completed conclusions. */
    void checkPartition(Phase phase) {
        checkpoint();
        if (phase != Phase.BUILD && phase != Phase.SOLVE) return;
        boolean compilation = phase == Phase.BUILD;
        var ledger = compilation ? compilationLedger : searchLedger;
        if (ledger.rejected()) throw new Exhausted(Limit.SEARCH_LIMIT, rejectionDetail(ledger.ticks(), compilation));
    }

    // The sum of two nonnegative tick counters may need the unsigned high bit.
    static long combinedUnits(long search, long compilation) {
        long ticks = search + compilation;
        return (ticks >>> Integer.numberOfTrailingZeros(WORK_SCALE)) + ((ticks & (WORK_SCALE - 1)) == 0 ? 0 : 1);
    }

    static long units(long ticks) {
        return ticks / WORK_SCALE + (ticks % WORK_SCALE == 0 ? 0 : 1);
    }

    private void accountCharge(long ticks, boolean compilation, boolean refused) {
        PlanningCostTrace trace = costTrace;
        if (countThreadWork) {
            WorkerWork counter = workerWork();
            counter.advance(ticks, compilation, refused);
            if (trace != null) trace.charge(counter.trace, ticks, compilation);
        } else if (trace != null) trace.charge(ticks, compilation);
    }

    /**
     * Fractional costs belong to the state being resumed. Accumulate the
     * change in the rounded total across visits to the same state. A
     * positive visit can legitimately cost zero more units. Detect stalls
     * with the raw tick mark, never with the rounded delta.
     * Like Meter, mutated by the owner of the continuation only.
     */
    static final class Charges {
        private long ticks;

        void reset() { ticks = 0; }

        long pending(PlanningBudget budget, long start) {
            return pendingTicks(budget.threadTicks() - start);
        }

        long add(PlanningBudget budget, long start) {
            return addTicks(budget.threadTicks() - start);
        }

        long pendingSearch(PlanningBudget budget, long start) {
            return pendingTicks(budget.threadSearchTicks() - start);
        }

        long addSearch(PlanningBudget budget, long start) {
            return addTicks(budget.threadSearchTicks() - start);
        }

        private long pendingTicks(long additional) {
            return combinedUnits(ticks, additional) - combinedUnits(ticks, 0);
        }

        long addTicks(long additional) {
            long units = pendingTicks(additional);
            ticks += additional;
            return units;
        }
    }

    /**
     * Service of one retained computation. Only the current call has a worker
     * baseline. Accumulate fractional ticks before rounding, excluding both
     * concurrent siblings and other frontiers visited during a suspension.
     * The request ledger remains the authority for hard limits.
     */
    static final class Meter implements AutoCloseable {
        private WorkerWork worker;
        private long search, compilation;
        private long searchStart, compilationStart;

        Meter enter(PlanningBudget budget) {
            if (worker != null) throw new IllegalStateException("Meter already in use");
            worker = budget.measuredWorker();
            searchStart = worker.searchTicks;
            compilationStart = worker.compilationTicks;
            return this;
        }

        private long searchTicks() {
            return worker == null ? search : search + (worker.searchTicks - searchStart);
        }

        private long compilationTicks() {
            return worker == null ? compilation : compilation + (worker.compilationTicks - compilationStart);
        }

        // An enclosing owner may perform a separate check of this
        // proposal. The request has already been charged for that work.
        void includeSearchTicks(long ticks) {
            if (worker != null || ticks < 0) throw new IllegalStateException("Invalid external visit");
            search += Math.min(ticks, Long.MAX_VALUE - search);
        }

        long search() { return units(searchTicks()); }
        long compilation() { return units(compilationTicks()); }
        long work() { return combinedUnits(searchTicks(), compilationTicks()); }

        @Override public void close() {
            search = searchTicks();
            compilation = compilationTicks();
            worker = null;
        }
    }

    WorkerWork measuredWorker() {
        if (!countThreadWork) countThreadWork = true;
        return workerWork();
    }

    // A mark is local to ONE synchronous invocation. Subtract before
    // rounding. A continuation spanning invocations must keep a Meter.
    long threadTicks() {
        WorkerWork worker = measuredWorker();
        return worker.searchTicks + worker.compilationTicks;
    }

    long workSince(long mark) { return combinedUnits(threadTicks() - mark, 0); }

    // A scheduling slice must yield even when it only prepares caches or
    // presents an incumbent. This clock never debits the solver.
    long serviceTicks() { return measuredWorker().serviceTicks(); }

    // Only the FIFO worker visit pays for traversing a stack of relays.
    // A leaf's cost to its competitors is independent of that stack.
    long turnTicks() { return measuredWorker().turnTicks(); }

    void relay() {
        checkpoint();
        if (countThreadWork) workerWork().relayTicks += WORK_SCALE;
    }

    long serviceSince(long mark) { return combinedUnits(serviceTicks() - mark, 0); }

    // A turn lives only on its executing worker. Continuations move between
    // workers with the ticket's measured service, never with a clock mark.
    AnytimeQueue.Route route() {
        var turn = workerWork().turn;
        return turn == null ? null : turn.route();
    }

    long forkRoom() {
        var worker = workerWork();
        return worker.turn == null ? Long.MAX_VALUE : worker.turn.forkRoom(worker.turnTicks());
    }

    // Every supplier on this worker draws from the same partition visit,
    // even if a different supplier started it. Leave one service unit for
    // the new cursor after the dispatch itself.
    boolean canTransfer() {
        var worker = workerWork();
        var visit = worker.visit;
        if (visit == null || !visit.canTransfer()) return false;
        var turn = worker.turn;
        long now = worker.turnTicks();
        return turn == null || !turn.spent(now) && turn.forkRoom(now) >= 2L * WORK_SCALE;
    }

    AnytimeQueue.Turn enterTurn(AnytimeQueue.Turn turn) {
        var worker = measuredWorker();
        var outer = worker.turn;
        worker.turn = turn;
        return outer;
    }

    void leaveTurn(AnytimeQueue.Turn turn, AnytimeQueue.Turn outer) {
        var worker = workerWork();
        if (worker.turn != turn) throw new IllegalStateException("Wrong owner of scheduling turn");
        worker.turn = outer;
    }

    /** Cooperative handoff at a safe cursor boundary. Never a stop condition. */
    boolean yieldRequested() {
        var worker = workerWork();
        return worker.yielded(worker.turn);
    }

    boolean yieldRequested(AnytimeQueue.Turn turn) {
        return workerWork().yielded(turn);
    }

    /** A standalone step has no owner to schedule its next operation. */
    boolean continueTurn() {
        var worker = workerWork();
        return (worker.turn != null || worker.visit != null && worker.visit.partition()) && !worker.yielded(worker.turn);
    }

    /** Cumulative display units. Do not subtract two rounded readings. */
    long threadWork() {
        WorkerWork counter = measuredWorker();
        return combinedUnits(counter.searchTicks, counter.compilationTicks) + counter.annotations;
    }

    /** Search continuation quotas exclude structural cache misses as well. */
    long threadSearchWork() {
        return units(threadSearchTicks());
    }

    /** Raw marks for the same call only. A suspended search keeps the
     * difference in ticks, never the mark or the worker that issued it. */
    long threadSearchTicks() { return measuredWorker().searchTicks; }

    long searchSince(long tickMark) { return units(threadSearchTicks() - tickMark); }

    /** @deprecated Compatibility query for 0.5 hosts. There is only one planning engine. */
    @Deprecated
    public boolean nextEnabled() { return true; }

    /** Optional unit-transfer orientation during acyclic domain compilation. */
    public PlanningBudget acyclicUnitFlow(boolean enabled) {
        acyclicUnitFlow = enabled;
        return this;
    }

    public boolean acyclicUnitFlow() { return acyclicUnitFlow; }

    /** Configure before submitting. Physical keys require an explicit unit contract. */
    public PlanningBudget unitCompatibility(java.util.function.BiPredicate<Object, Object> compatible) {
        compatibleUnits = java.util.Objects.requireNonNull(compatible);
        return this;
    }

    boolean sameUnit(Object a, Object b) {
        return a != null && b != null && compatibleUnits.test(a, b);
    }

    public Exhausted exhausted(Limit limit, String detail) {
        return exhausted(limit, detail, LimitSite.OTHER);
    }

    Limit lastObservedLimit() { return lastObservedLimit; }

    public Exhausted exhausted(Limit limit, String detail, LimitSite site) {
        lastObservedLimit = limit;
        // Snapshot the worker before nested scheduling and validation scopes unwind.
        var current = workerPhase();
        var context = traceContext();
        if (context == null) context = PlanningCostTrace.unscoped(current);
        lastLimit = new LimitEvent(limit, current, context, detail);
        note("limit_stage", context.origin() + "/" + context.stage());
        failureDetail = detail;
        note("limit", limit + ": " + detail);
        return new Exhausted(limit, detail, site);
    }

    public void failureDetail(String detail) {
        failureDetail = detail;
    }

    public String failureDetail() {
        return failureDetail;
    }

    /** A bounded trace of strategy transitions, not a record for every search node. */
    public synchronized void note(String stage, String detail) {
        String entry = stage + "@" + nodes() + ": " + detail;
        diagnostics.addLast(entry.length() > 768 ? entry.substring(0, 768) + "..." : entry);
        while (diagnostics.size() > 32) diagnostics.removeFirst();
    }

    public synchronized String diagnostics() {
        return String.join(" | ", diagnostics);
    }

    /**
     * Bounded control work can end a service slice, never a mathematical
     * search. Charge real control work (e.g. a queue scan) here. A call
     * which only relays to a child uses relay(): the child already
     * pays for its service. A control-only turn yields via AnytimeQueue.
     */
    void dispatch() { dispatch(1); }

    void dispatch(long units) {
        checkpoint();
        if (units < 0) throw new IllegalArgumentException("Negative dispatch work");
        if (countThreadWork) workerWork().auxiliaryTicks += units * WORK_SCALE;
    }

    /** Cancellation/time check without charging another search state. */
    public void checkpoint() {
        checkCancellation();
        checkDeadline();
    }

    private static final class AttemptStopped extends CancellationException {
        private final transient PlanningBudget account;

        AttemptStopped(PlanningBudget account) {
            super("Planning attempt stopped");
            this.account = account;
        }
    }

    boolean stoppedHere(Throwable failure) {
        return failure instanceof AttemptStopped stop && stop.account == this;
    }

    boolean sameRequest(PlanningBudget other) { return requestIdentity == other.requestIdentity; }

    void checkCancellation() {
        var owner = sponsor;
        if (cancelledByCaller(owner)) throw new CancellationException("Graph planning cancelled");
        if (attemptStopped || owner != null && owner.retiring) throw new AttemptStopped(this);
    }

    // A callback wrapper can look like a malformed word or an amount
    // overflow. Propagate terminal causes before an algorithm can reject
    // its candidate and retry. Leave async failures intact for join()
    // and keep supplier identity for shared attempts.
    private static boolean pollCancellation(BooleanSupplier callback) {
        try { return callback.getAsBoolean(); }
        catch (IllegalArgumentException | ArithmeticException failure) {
            PlanRetention.checkSignal(failure);
            throw failure;
        }
    }

    private long readClock() {
        try { return clock.getAsLong(); }
        catch (IllegalArgumentException | ArithmeticException failure) {
            PlanRetention.checkSignal(failure);
            throw failure;
        }
    }

    private void checkDeadline() {
        start();
        if (timeoutNanos != 0 && readClock() - started.get() >= timeoutNanos)
            throw exhausted(Limit.TIMEOUT, "active_wall_ms=" + runningWallNanos() / 1_000_000L + "/" + timeoutNanos / 1_000_000L);
    }

    /** Each attempt starts fresh clocks. Player cancellation and any live
     * allocations in the request's shared pools survive a hand-off. */
    PlanningBudget independentSolve(BooleanSupplier requestCancelled) {
        return newAttempt(new AttemptSignal(this, requestCancelled, false));
    }

    PlanningBudget reviewAttempt(BooleanSupplier caller) {
        return newAttempt(new AttemptSignal(this, caller, true));
    }

    // Standalone solves may follow a cancelled attempt. A live request's
    // review additionally observes the request stop, never the local stop.
    private record AttemptSignal(PlanningBudget parent, BooleanSupplier extra, boolean live)
            implements BooleanSupplier {
        public boolean getAsBoolean() {
            return parent.retiring || live && parent.cancelRequested.get() ||
                    extra != parent.cancelled && pollCancellation(extra) || pollCancellation(parent.cancelled);
        }
    }

    private PlanningBudget newAttempt(AttemptSignal signal) {
        var attempt = new PlanningBudget(timeoutNanos / 1_000_000L, searchLedger.units, compilationLedger.units,
                maxCachePreparationTicks / WORK_SCALE, workspace.shared, signal, clock).shareMemory(this);
        if (metricsEnabled()) attempt.enableMetrics();
        attempt.disabledAlgorithms = disabledAlgorithms;
        if (algorithmTrace != null) attempt.enableAlgorithmMetrics();
        return attempt;
    }

    /** The constructor supplies the shared portion. Configure once, before
     * publication or capture, with the width of the admitting scheduler. */
    public PlanningBudget parallelMemory(int workers, long bytesPerWorker) {
        if (started.get() != Long.MIN_VALUE) throw new IllegalStateException("Planning workspace already in use");
        workspace.parallel(workers, bytesPerWorker);
        return this;
    }

    /** Shared portion plus any worker credits. The global pool has a separate limit. */
    public long memoryLimitBytes() {
        return workspace.limit();
    }

    public void reserve(long bytes) {
        reserve(bytes, false);
    }

    void reserveExpansion(long bytes) {
        reserve(bytes, true);
    }

    private void reserve(long bytes, boolean expansion) {
        if (bytes < 0) throw new IllegalArgumentException("Negative memory reservation");
        var denied = admit(bytes);
        if (denied == null) return;
        if (!expansion && reclaim(bytes, Reclaim.REQUIRED)) {
            denied = admit(bytes);
            if (denied == null) return;
        }
        if (denied == LimitSite.GLOBAL_MEMORY)
            throw exhausted(Limit.MEMORY_LIMIT, "global_planning_memory; requested_bytes=" + bytes +
                    (expansion ? "; site=cartesian_expansion" : ""),
                    expansion ? LimitSite.GLOBAL_EXPANSION : LimitSite.GLOBAL_MEMORY);
        throw exhausted(Limit.MEMORY_LIMIT, "reserved_bytes=" + workspace.held() + "; requested_bytes=" + bytes +
                "; limit_bytes=" + memoryLimitBytes() + (expansion ? "; site=cartesian_expansion" : ""),
                expansion ? LimitSite.LOCAL_EXPANSION : LimitSite.OTHER);
    }

    interface Parked { boolean releaseFor(long shortage); }

    enum Pressure { CACHE, CHECKPOINT, RETIRE }
    interface Reclaimable { void trim(long request, Pressure level); }

    /** A stack per worker, not per suspended operation. On every tier give the
     * nearest owner first refusal. A parent may have cheap cache space even
     * when its child's only remaining option is abandoning useful work. */
    final class Retained implements AutoCloseable {
        private Reclaimable[] owners = new Reclaimable[2];
        private int depth;
        private boolean trimming;

        private void enter(Reclaimable state) {
            if (depth == owners.length) owners = java.util.Arrays.copyOf(owners, depth * 2);
            owners[depth++] = state;
        }

        private void trim(long request, Pressure level) {
            for (int i = depth - 1; i >= 0 && shortage(request) > 0; i--)
                owners[i].trim(request, level);
        }

        @Override public void close() {
            if (depth == 0) throw new IllegalStateException("Unbalanced retained work");
            owners[--depth] = null;
        }
    }

    /** Scope is synchronous and must be closed before returning a slice. */
    Retained retained(Reclaimable state) {
        WorkerWork worker = workerWork();
        if (worker.retained == null) worker.retained = new Retained();
        worker.retained.enter(state);
        return worker.retained;
    }

    long shortage(long bytes) { return workspace.shortage(bytes); }

    private enum Reclaim { CACHE_ONLY, OPTIONAL, REQUIRED }

    private boolean reclaim(long bytes, Reclaim mode) {
        if (bytes > memoryLimitBytes() || bytes == 0) return false;
        WorkerWork worker = workers.peek();
        if (worker == null) return false;
        var current = worker.retained;
        if (current != null && current.trimming) return false;
        if (current != null && current.depth == 0) current = null;
        if (current == null && (mode != Reclaim.OPTIONAL || worker.parked == null)) return false;
        long need = shortage(bytes);
        if (need > workspace.held()) return false;
        if (need > 0 && current != null) {
            checkpoint();
            current.trimming = true;
            try {
                current.trim(bytes, Pressure.CACHE);
                if (mode == Reclaim.REQUIRED) {
                    current.trim(bytes, Pressure.CHECKPOINT);
                    current.trim(bytes, Pressure.RETIRE);
                }
            } finally { current.trimming = false; }
            need = shortage(bytes);
        }
        if (need > 0 && (mode != Reclaim.OPTIONAL || worker.parked == null || !worker.parked.releaseFor(need))) return false;
        checkpoint();
        return true;
    }

    // Synchronous and worker-local. A different search must never dismantle
    // a suspended view, even when both share a planning account.
    Parked parked(Parked parked) {
        WorkerWork worker = workerWork();
        Parked previous = worker.parked;
        worker.parked = parked;
        return previous;
    }

    /** A speculative index or sample must never retire a parked frontier.
     * Testing availableBytes() before a reclaiming request is insufficient:
     * another worker can still consume that space between the two calls. */
    boolean tryReserveSpare(long bytes) {
        if (bytes < 0) throw new IllegalArgumentException("Negative memory reservation");
        checkpoint();
        return admit(bytes) == null;
    }

    /** Borrow only from reconstructible caches, never from a live search checkpoint. */
    boolean tryReserveAfterCache(long bytes) {
        return tryReserveSpare(bytes) || reclaim(bytes, Reclaim.CACHE_ONLY) && admit(bytes) == null;
    }

    /** Optional strategies may decline a workspace without exhausting the order. */
    boolean tryReserve(long bytes) {
        if (tryReserveSpare(bytes)) return true;
        return reclaim(bytes, Reclaim.OPTIONAL) && admit(bytes) == null;
    }

    private LimitSite admit(long bytes) {
        return workspace.admit(bytes, currentAlgorithm());
    }

    public void release(long bytes) {
        workspace.release(bytes, currentAlgorithm());
    }

    /** Attach before publishing this budget to snapshot or worker threads. */
    public PlanningBudget memory(PlanningMemory memory) {
        workspace.attach(memory);
        return this;
    }

    PlanningBudget shareMemory(PlanningBudget parent) {
        workspace.borrow(parent.workspace);
        acyclicUnitFlow = parent.acyclicUnitFlow;
        compatibleUnits = parent.compatibleUnits;
        requestIdentity = parent.requestIdentity;
        return this;
    }

    /** Called after all request workers and temporary workspaces have been disposed. */
    public void closeMemory() {
        if (algorithmTrace != null) algorithmTrace.seal();
        workspace.close();
    }

    /** Stop only sibling work of the outgoing mode. Public cancellation remains observable while switching. */
    void stopAttempt() { attemptStopped = true; }

    // A terminal planning failure can still have outstanding partitions on
    // either account. Stop both without relabeling the caller's request.
    void stopWorkers() { retiring = true; stopAttempt(); }

    boolean requestCancelled() { return cancelledByCaller(sponsor); }

    private boolean cancelledByCaller(PlanningBudget owner) {
        return Thread.currentThread().isInterrupted() || cancelRequested.get() ||
                owner != null && (owner.cancelRequested.get() ||
                        !observes(owner) && pollCancellation(owner.cancelled)) ||
                pollCancellation(cancelled);
    }

    private boolean observes(PlanningBudget owner) {
        return cancelled == owner.cancelled ||
                cancelled instanceof AttemptSignal signal && signal.parent == owner;
    }

    boolean requestCancelled(BooleanSupplier extra) {
        return requestCancelled() || extra != cancelled && pollCancellation(extra);
    }

    // A borrowed ledger is independent again after its partitions drain.
    // Forward explicit stops, but never poison it on internal retirement.
    void bindStage(PlanningBudget owner) {
        sponsor = owner;
        bindCancellation(owner::cancel);
    }

    // At most one scheduler owns this request. Publish the listener before
    // reading the flag so a cancellation racing admission cannot be lost.
    void bindCancellation(Runnable listener) {
        cancelListener = listener;
        if (cancelRequested.get()) listener.run();
    }

    void unbindCancellation() {
        cancelListener = null;
        sponsor = null;
    }

    boolean explicitlyCancelled() { return cancelRequested.get(); }

    /** Passive observation only. Do not expose a cancellation setter or retain the account. */
    BooleanSupplier cancellationFlag() { return cancelRequested::get; }

    public void cancel() {
        if (cancelRequested.compareAndSet(false, true)) {
            var listener = cancelListener;
            if (listener != null) listener.run();
        }
    }

    public long nodes() {
        return combinedUnits(searchLedger.ticks(), compilationLedger.ticks());
    }

    /** Request clock, including simultaneous branches. Never use for per-arm charging. */
    long searchTicks() { return searchLedger.ticks(); }
    public long searchWork() { return searchLedger.work(); }
    public long compilationWork() { return compilationLedger.work(); }

    // A final partially consumed unit can still have spendable ticks.
    boolean workRejected() { return searchLedger.rejected() || compilationLedger.rejected(); }
    long remainingCompilationWork() { return compilationLedger.remaining(); }
    long remainingWork() { return searchLedger.remaining(); }

    /** A new integer search turn needs a positive whole-unit grant. Deny
     * admission without inventing an extra solver step or charging a probe. */
    long requireSearchRoom() {
        // Return the same positive snapshot that justified admission. A
        // second read could observe a sibling's debit and issue a zero
        // grant to a paused child. Each actual debit is checked as usual.
        long room = remainingWork();
        if (room > 0) return room;
        checkpoint();
        throw exhausted(Limit.SEARCH_LIMIT, "search_work=" + searchWork() + "/" + searchLedger.units);
    }

    long availableBytes() { return workspace.available(); }
    public long reservedBytes() { return workspace.held(); }
    public long peakBytes() { return workspace.peak(); }

    public long waitingNanos() {
        return (started.get() == Long.MIN_VALUE ? readClock() : started.get()) - submitted;
    }

    public long elapsedNanos() {
        return readClock() - submitted;
    }

    public long runningWallNanos() {
        return started.get() == Long.MIN_VALUE ? 0 : readClock() - started.get();
    }

    private Phase workerPhase() {
        var scope = workerWork().scope;
        return scope == null ? phase : scope.current;
    }

    /** A limit may be recovered by another strategy. It is not a proof or a final outcome. */
    public record LimitEvent(Limit limit, Phase phase, PlanningCostTrace.Context context, String detail) {}

    /** Snapshot after a slice. First verified time is -1 until accepted, lastLimit is null until exhaustion. */
    public record NextMetrics(PlanningCostTrace.Snapshot pipeline, long firstVerifiedElapsedNanos,
                              long peakReservedBytes, LimitEvent lastLimit) {}

    public synchronized NextMetrics nextMetrics() {
        return new NextMetrics(pipelineMetrics(), telemetry == null ? -1 : telemetry.firstVerifiedNanos(), peakBytes(), lastLimit);
    }

    public synchronized void enableMetrics() {
        if (costTrace == null) costTrace = new PlanningCostTrace(this::workerPhase, () -> workerWork().trace);
        if (telemetry == null) telemetry = new PlanningTelemetry();
    }

    public synchronized void enableAlgorithmMetrics() {
        if (algorithmTrace == null) algorithmTrace = new AlgorithmTrace(this);
        if (telemetry == null) telemetry = new PlanningTelemetry();
    }

    /** Inspect a live order or the final account. Never calls into a search cursor. */
    public AlgorithmMetrics algorithmMetrics() {
        var trace = algorithmTrace;
        return trace == null ? AlgorithmMetrics.capture(searchLedger, compilationLedger, 0, 0,
                Map.of(), List.of(), List.of()) : trace.snapshot(searchLedger, compilationLedger);
    }

    /** Exclusive costs since metrics were enabled; outcomes remain available through candidates(). */
    public PlanningCostTrace.Snapshot pipelineMetrics() {
        PlanningCostTrace trace = costTrace;
        return trace == null ? new PlanningCostTrace.Snapshot(Map.of()) : trace.snapshot();
    }

    PlanningCostTrace.Scope trace(PlanningCostTrace.Origin origin, PlanningCostTrace.Stage stage) {
        PlanningCostTrace trace = costTrace;
        return trace == null ? null : trace.enter(origin, stage);
    }

    PlanningCostTrace.Scope trace(PlanningCostTrace.Stage stage) { return trace(null, stage); }

    PlanningCostTrace.Context traceContext() {
        PlanningCostTrace trace = costTrace;
        return trace == null ? null : trace.context();
    }

    PlanningCostTrace.Scope trace(PlanningCostTrace.Context context) {
        return context == null ? null : trace(context.origin(), context.stage());
    }

    boolean metricsEnabled() {
        return telemetry != null;
    }

    void strategyTicks(String name, long ticks, long nanos) {
        var stats = telemetry;
        if (stats != null) stats.strategyTicks(name, ticks, nanos);
    }

    /** Hold the shared account until this worker exits, even without timing.
     * External snapshot owners use this scope across the actual provider call. */
    public WorkScope work(Phase initial) {
        var account = workspace.account();
        if (telemetry == null) return account == null ? null : new WorkScope(null, initial, account);
        WorkerWork worker = workerWork();
        if (worker.scope != null) throw new IllegalStateException("Nested planning timing scope");
        WorkScope scope = new WorkScope(worker, initial, account);
        worker.scope = scope;
        if (telemetry.enter()) workers.follow(worker);
        return scope;
    }

    /** Active wall sums across workers. CPU time excludes waiting and is -1 when unavailable. */
    public Metrics metrics() {
        var stats = telemetry;
        var current = workers.peek();
        if (current != null && current.scope != null) current.scope.flush();
        return PlanningTelemetry.snapshot(stats, this, searchLedger.units);
    }

    public record StrategyMetrics(long chargedWork, long activeNanos, long steps) {}

    /** Bounded aggregates only: no plans, stock keys or per-candidate archives are retained. */
    public record CandidateCounts(long proposed, long accepted, long rejected, long inconclusive,
                                  long abandoned, long invalid, long validationWork, long validationNanos) {}

    public record CandidateMetrics(Map<CandidateOrigin, CandidateCounts> origins,
                                   long firstVerifiedSearchWork, long firstVerifiedCompilationWork,
                                   long firstVerifiedElapsedNanos) {}

    public CandidateMetrics candidates() {
        var stats = telemetry;
        return stats == null ? new CandidateMetrics(Map.of(), -1, -1, -1) : stats.candidates();
    }

    PlanningTelemetry.Observation observeCandidate(CandidateOrigin origin) {
        var stats = telemetry;
        return stats == null ? null : stats.observe(this, origin);
    }

    public record Metrics(Map<Phase, Long> activeNanos, Map<Phase, Long> cpuNanos, long peakActiveWorkers,
                          long maxWorkSliceNanos, long peakReservedBytes, Map<String, StrategyMetrics> strategies,
                          long searchWork, long compilationWork, long workLimitPerAccount) {}

    public final class WorkScope implements AutoCloseable {

        private Phase current;
        private final long beginning;
        private long last, cpu;
        private boolean closed;
        private final Thread owner = Thread.currentThread();
        private final WorkerWork worker;
        private final PlanningMemory.Account account;
        private final AlgorithmTrace.Scope observation;

        private WorkScope(WorkerWork worker, Phase initial, PlanningMemory.Account account) {
            this.worker = worker;
            this.account = account;
            current = initial;
            last = beginning = worker == null ? 0 : System.nanoTime();
            cpu = worker == null ? -1 : cpuNow();
            if (account != null) account.enter();
            try {
                observation = algorithm("runtime.worker");
            } catch (RuntimeException | Error failure) {
                if (account != null) account.leave();
                throw failure;
            }
        }

        private void flush() {
            long now = System.nanoTime(), cpuTime = cpuNow();
            telemetry.record(current, now - last, cpu >= 0 && cpuTime >= cpu ? cpuTime - cpu : -1);
            last = now;
            cpu = cpuTime;
        }

        @Override
        public void close() {
            if (closed) return;
            if (owner != Thread.currentThread()) throw new IllegalStateException("Foreign timing scope");
            closed = true;
            try {
                if (observation != null) observation.close();
            } finally {
                try {
                    if (worker != null) {
                        worker.scope = null;
                        try { flush(); }
                        finally { telemetry.leave(System.nanoTime() - beginning); }
                    }
                } finally {
                    if (account != null) account.leave();
                }
            }
        }
    }

    AlgorithmTrace.Scope currentAlgorithm() { return algorithmTrace == null ? null : workerWork().algorithm; }
    void currentAlgorithm(AlgorithmTrace.Scope scope) { workerWork().algorithm = scope; }

    static long cpuNow() { return PlanningTelemetry.cpuNow(); }

    public static final class Exhausted extends RuntimeException {

        private final Limit limit;
        private final LimitSite site;

        public Exhausted() {
            this(Limit.SEARCH_LIMIT);
        }

        public Exhausted(Limit limit) {
            this(limit, "");
        }

        public Exhausted(Limit limit, String detail) {
            this(limit, detail, LimitSite.OTHER);
        }

        private Exhausted(Limit limit, String detail, LimitSite site) {
            super("GRAPH_" + limit + (detail.isEmpty() ? "" : " (" + detail + ")"));
            this.limit = limit;
            this.site = site;
        }

        public LimitSite site() {
            return site;
        }

        public Limit limit() {
            return limit;
        }
    }
}
