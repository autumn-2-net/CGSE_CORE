// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import static org.cgse.core.PlanRetention.cause;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BiConsumer;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bounded FIFO work slices shared by orders and their parallel construction batches. */
public final class PlanningScheduler implements AutoCloseable {

    public interface Work<T> {

        boolean advance(Slice slice);

        /** Compatibility boundary for host work written against the original boolean API. */
        default TaskTransition resume(Slice slice) {
            if (advance(slice)) return TaskTransition.FINISHED;
            if (slice != null) slice.checkContinuation();
            return TaskTransition.suspended(waitingFor());
        }

        T result();

        default void close() {}

        default CompletableFuture<?> waitingFor() {
            return null;
        }

        /** A staged request may change its solve account without changing admission. */
        default PlanningBudget activeBudget() { return null; }

        default T limited(PlanningBudget.Exhausted limit) {
            throw limit;
        }
    }

    /** New cursors return their state and wake dependency together. */
    public interface Cursor<T> extends Work<T> {
        @Override TaskTransition resume(Slice slice);
        @Override default boolean advance(Slice slice) { return resume(slice).finished(); }
    }

    private volatile boolean closed;
    private final int workers;
    private final int maxRequests;
    private final int stepsPerSlice;
    private final long nanosPerSlice;
    private final ThreadPoolExecutor executor;
    private final Set<Job<?>> jobs = ConcurrentHashMap.newKeySet();
    // A cancelled future releases admission before its last partition exits.
    // Protect both identities until cleanup even across scheduler replacement.
    // Weak keys avoid anchoring an abandoned scheduler through a suspended job.
    private static final Set<Job<?>> owners = Collections.newSetFromMap(new java.util.WeakHashMap<>());
    private final AtomicInteger admitted = new AtomicInteger();
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger peakActive = new AtomicInteger();
    private final AtomicLong slices = new AtomicLong();
    private final AtomicLong activeNanos = new AtomicLong();

    // The index identifies the actual worker servicing this slice. A resumed
    // branch never carries its previous thread's spending priority with it.
    private static final class PlannerThread extends Thread {
        private final int index;

        PlannerThread(Runnable task, int id, int width) {
            super(task, "GTL-Graph-Planner-" + id);
            index = Math.floorMod(id - 1, width);
            setDaemon(true);
        }
    }

    static int workerIndex() {
        return Thread.currentThread() instanceof PlannerThread t ? t.index : -1;
    }

    public PlanningScheduler(int workers, int maxRequests, int stepsPerSlice, long nanosPerSlice) {
        if (workers <= 0 || maxRequests <= 0 || stepsPerSlice <= 0 || nanosPerSlice <= 0)
            throw new IllegalArgumentException("Invalid scheduling limits");
        this.workers = workers;
        this.maxRequests = maxRequests;
        this.stepsPerSlice = stepsPerSlice;
        this.nanosPerSlice = nanosPerSlice;
        var ids = new AtomicInteger();
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.multiplyExact(maxRequests, workers + 1)),
                task -> new PlannerThread(task, ids.incrementAndGet(), workers), new ThreadPoolExecutor.AbortPolicy());
    }

    // Claim built-in state before even a refusal path can close it. A
    // prepared catalog can use a separate compilation account. Do not call
    // custom Work callbacks from the caller or while holding the registry.
    private static PlanningBudget boundAccount(Work<?> work) {
        if (work instanceof GraphPlanningWork<?> job) return job.ownerBudget();
        if (work instanceof GraphCompilation<?> job) return job.ownerBudget();
        if (work instanceof CatalystPlanningWork<?> job) return job.ownerBudget();
        if (work instanceof CapturedCatalog<?>.Work job) return job.ownerBudget();
        if (work instanceof CapturedProofWork proof) return proof.activeBudget();
        if (work instanceof PreparedCatalog<?>.Build job) return job.ownerBudget();
        if (work instanceof RequestPlanningWork<?> request) return request.activeBudget();
        return null;
    }

    /** Same owner, queue and cancellation protocol as submit(), with early read access. */
    public <K> PlanningSubmission<K> submitProgressive(RequestPlanningWork<K> work, PlanningBudget budget) {
        return new PlanningSubmission<>(work.updates(), submit(work, budget),
                budget.cancellationFlag(), work.deliveryClock());
    }

    public <T> CompletableFuture<T> submit(Work<T> work, PlanningBudget budget) {
        var bound = boundAccount(work);
        Job<T> job = new Job<>(work, budget, bound);
        synchronized (owners) {
            for (var active : owners) {
                if (active.work == work || active.owns(budget) || bound != null && active.owns(bound)) {
                    // No transfer of either argument. Even closing a distinct
                    // Work could access the active account (or vice versa).
                    return CompletableFuture.failedFuture(new IllegalStateException("Planning request already owned"));
                }
            }
            if (bound != null && bound != budget) job.borrowed.add(bound);
            owners.add(job);
        }
        // A dependent can submit from a cancellation callback before our
        // completion callback runs. Reclaim only terminal owners, and only
        // under pressure. Draining and memory ownership are independent.
        if (admitted.get() >= maxRequests) {
            for (var active : jobs) if (active.bound && active.future.isDone()) active.withdraw();
        }
        if (admitted.incrementAndGet() > maxRequests) {
            admitted.decrementAndGet();
            var refusal = new PlanningBudget.Exhausted(PlanningStatus.Stop.QUEUE_LIMIT);
            // Admission failures are terminal. Do not run arbitrary user
            // work (including limited()) when a request never owned a slot.
            if (work instanceof RequestPlanningWork<?> request) request.reject(refusal);
            return CompletableFuture.failedFuture(cleanup(job, null, refusal));
        }
        for (var account : job.borrowed) account.bindStage(budget);
        jobs.add(job);
        // A concurrent close may complete the future before this handler
        // is installed. Bind first, so retirement always detaches it last.
        budget.bindCancellation(job::withdraw);
        job.bound = true;
        job.future.whenComplete((result, error) -> {
            // dispose releases admission before publishing. An ordinary
            // negative answer or resource limit is not a cancellation.
            if (error != null && (job.future.isCancelled() || !job.admissionReleased.get())) budget.cancel();
            job.withdraw();
        });
        // Register before checking the gate: a submission racing shutdown
        // is either visible in jobs or rejected here, including reentry via cancel.
        if (closed) job.retire(new RejectedExecutionException("Scheduler closed"));
        else job.enqueue();
        return job.future;
    }

    private static int priority(Throwable failure) {
        Throwable root = cause(failure);
        if (root == null) return 0;
        return root instanceof PlanningBudget.Exhausted ? 1 : 2 + PlanRetention.severity(root);
    }

    private static Throwable stronger(Throwable first, Throwable next) {
        return priority(first) >= priority(next) ? first : next;
    }

    private static Throwable cleanup(Job<?> owner, Object value, Throwable failure) {
        try {
            if (owner.releaseFailure != null)
                failure = PlanRetention.cleanupFailure(owner.work, owner.budget, value, failure, owner.releaseFailure);
            return PlanRetention.retire(owner.work, owner.budget, value, failure);
        } finally {
            for (var borrowed : owner.borrowed) borrowed.unbindCancellation();
            owner.budget.unbindCancellation();
            try { owner.budget.closeMemory(); }
            finally { synchronized (owners) { owners.remove(owner); } }
        }
    }

    public int parallelism() {
        return workers;
    }

    public int peakActive() {
        return peakActive.get();
    }

    public long slices() {
        return slices.get();
    }

    public long activeNanos() {
        return activeNanos.get();
    }

    public int pendingRequests() {
        return admitted.get();
    }

    @Override
    public void close() {
        closed = true;
        for (Job<?> job : jobs) job.future.cancel(false);
        for (Runnable task : executor.shutdownNow()) if (task instanceof QueuedTask queued) queued.abandon();
    }

    private interface QueuedTask extends Runnable {

        Job<?> owner();
        void abandon();
    }

    public final class Slice {

        private final Job<?> owner;
        private final PlanningBudget account;
        private final WorkerVisit visit;

        private Slice(Job<?> owner, PlanningBudget account, WorkerVisit visit) {
            this.owner = owner;
            this.account = account;
            this.visit = visit;
        }

        /** Same queued request and cancellation ownership, independent solve account. */
        Slice withBudget(PlanningBudget account) {
            if (this.account == account) return this;
            owner.claimStage(account);
            visit.attach(account);
            return new Slice(owner, account, visit);
        }

        // A ticket may finish before its cancellation listener runs. An
        // independent stage may also outlive cancellation of the admission
        // account. Check both before taking more work on any partition.
        private void checkOwner() {
            if (owner.withdrawn())
                throw new java.util.concurrent.CancellationException();
        }

        // The previous operation may itself have raised a cooperative
        // stop. Check it before invoking another cursor or parking a job.
        private void checkContinuation() {
            // A live supplier owns the next cooperative checkpoint. Polling
            // here can consume its signal before its join reports the cause.
            if (owner.withdrawn() || !owner.supplying() && account.requestCancelled())
                throw new java.util.concurrent.CancellationException();
        }

        /** Admit one step without billing the caller for scheduling it. */
        public boolean nextUncharged() {
            // An advance can perform many charged arithmetic operations. Count
            // their deterministic effort as well as continuation calls, so one
            // expensive order yields even before its wall-time slice expires.
            if (visit.finished()) return false;
            checkOwner();
            account.checkpoint();
            visit.admitted();
            return true;
        }

        public PlanningBudget budget() {
            return account;
        }

        public int parallelism() {
            return workers;
        }

        // The owner releases its own slot on WAITING. With other orders
        // already queued, keep running inline instead of joining their tail.
        int availableWidth() {
            if (workers == 1 || !executor.getQueue().isEmpty()) return 1;
            return Math.max(1, workers - active.get() + 1);
        }

        int searchWidth() { return searchWidth(workers); }

        int searchWidth(long ready) {
            return workers == 1 || ready <= 1 ? 1 : width(ready, account.remainingWork());
        }

        int compilationWidth(int ready) {
            return workers == 1 || ready <= 1 ? 1 : width(ready, account.remainingCompilationWork());
        }

        // Each independent worker needs one paid operation. Request work and
        // a competing ticket are shared. FIFO time is per worker, so parallel
        // lanes inherit the same remaining duration without dividing it again.
        // One lane denotes inline execution, including at the budget boundary.
        private int width(long ready, long remaining) {
            if (donationTicks() < PlanningBudget.WORK_SCALE) return 1;
            long capacity = Math.min(remaining, account.forkRoom() / PlanningBudget.WORK_SCALE);
            return (int) Math.max(1, Math.min(Math.min(workers, ready), capacity));
        }

        // Divide only a competing parent's service allowance. The work
        // ledgers remain request-wide and are charged by actual operations.
        long concurrentGrant(int lanes) {
            long grant = Math.min(donationTicks(), account.forkRoom() / lanes);
            if (grant < PlanningBudget.WORK_SCALE) return 0;
            long room = Math.min(account.remainingWork(), account.remainingCompilationWork()) / lanes;
            return room >= PlanningBudget.combinedUnits(grant, 0) ? grant : room * PlanningBudget.WORK_SCALE;
        }

        private long donationTicks() {
            var current = account.measuredWorker().visit;
            return current == null ? 0 : current.donationTicks();
        }

        /** A stolen continuation shares the worker's original visit. Pay for
         * the handoff only if at least one service unit remains after it. */
        boolean tryDispatchWorker() {
            if (!account.canTransfer() || account.remainingWork() == 0) return false;
            checkOwner();
            account.dispatch();
            return true;
        }

        /** Private result buffers, merged in submission order. Never wait inside the pool. */
        public <R> CompletableFuture<List<R>> fork(List<? extends Supplier<R>> partitions) {
            return fork(PlanningBudget.Phase.BUILD, partitions);
        }

        /**
         * Submit every explicit partition to the FIFO. When service is left it
         * is donated to the wave. After exhaustion each required partition has
         * to dequeue on its own visit. In either case a competing algorithm's
         * grant still applies. Automatic callers check width before splitting.
         */
        public <R> CompletableFuture<List<R>> fork(PlanningBudget.Phase phase, List<? extends Supplier<R>> partitions) {
            return fork(phase, snapshot(partitions, workers), Function.identity());
        }

        // Capture before submitting any supplier. Check the actual snapshot bound
        // while copying, so a caller cannot race admission or force an unbounded copy.
        private static <R> List<Supplier<R>> snapshot(List<? extends Supplier<R>> partitions, long maximum) {
            var tasks = new ArrayList<Supplier<R>>();
            for (var task : partitions) {
                if (tasks.size() >= maximum) throw new IllegalArgumentException("Too many parallel partitions");
                tasks.add(java.util.Objects.requireNonNull(task));
            }
            return tasks;
        }

        private <R, T> CompletableFuture<T> fork(PlanningBudget.Phase phase, List<? extends Supplier<R>> partitions,
                                                  Function<List<R>, T> project) {
            return fork(phase, partitions, project, null);
        }

        // Only uncontested, one-cursor-per-lane portfolios can renew. They
        // use the same FIFO and cancellation owner as the initial admission.
        CompletableFuture<?> stream(List<Supplier<Boolean>> tasks, PlanningWave.Exchange exchange) {
            if (account.forkRoom() != Long.MAX_VALUE) throw new IllegalStateException("Competing turn");
            return fork(PlanningBudget.Phase.SOLVE, tasks, ignored -> null, exchange);
        }

        private <R, T> CompletableFuture<T> fork(PlanningBudget.Phase phase, List<? extends Supplier<R>> partitions,
                                                 Function<List<R>, T> project, PlanningWave.Exchange stream) {
            int size = partitions.size();
            if (size > workers) throw new IllegalArgumentException("Too many parallel partitions");
            // Capture the producer independently of the ticket receiving
            // service. The worker starts its own clock and workspace marks.
            var context = account.traceContext();
            var algorithms = account.traceAlgorithms();
            var producer = algorithms == null ? null : algorithms.currentProbe();
            long left = size == 0 ? 0 : donationTicks();
            var receipt = left < PlanningBudget.WORK_SCALE ? null : account.measuredWorker().visit.receipt();
            long grant = receipt == null ? (long) stepsPerSlice * PlanningBudget.WORK_SCALE : left;
            var route = size == 0 ? null : account.route();
            var children = new ArrayList<CompletableFuture<R>>(size);
            for (int i = 0; i < size; i++) children.add(new CompletableFuture<>());
            // Register before submitting. A cancelled public future is not a
            // signal that the suppliers have dropped their working sets.
            var drained = CompletableFuture.allOf(children.toArray(CompletableFuture[]::new));
            if (route != null) drained = route.settleAfter(drained);
            // allOf is a drain barrier, not an arbitration rule. Its exception
            // can be an ordinary deadline even if another supplier failed fatally.
            var result = drained.handle((ignored, failure) -> {
                if (failure != null) {
                    Throwable winner = null;
                    for (var child : children) if (child.isCompletedExceptionally()) {
                        try { child.join(); }
                        catch (CompletionException | java.util.concurrent.CancellationException stopped) {
                            winner = stronger(winner, stopped);
                        }
                    }
                    throw new CompletionException(cause(winner));
                }
                return project.apply(children.stream().map(CompletableFuture::join).toList());
            });
            // The public projection may be cancelled before the suppliers
            // exit. Conversely, close() must observe a settled projection
            // before releasing its own search buffers and global account.
            owner.track(result, drained, algorithms == null ? null : route);
            for (int i = 0; i < size; i++) {
                var child = children.get(i);
                try {
                    var partition = partitions.get(i);
                    if (!owner.schedule(new QueuedTask() {
                        public Job<?> owner() { return owner; }

                        private boolean resumed;

                        @Override
                        public void run() {
                            long start = enter();
                            try {
                                R value;
                                long allowance = resumed ? (long) stepsPerSlice * PlanningBudget.WORK_SCALE : grant;
                                boolean renew;
                                try (var timing = account.work(phase); var costs = account.trace(context);
                                     var visit = new WorkerVisit(stepsPerSlice, nanosPerSlice)
                                             .beginPartition(account, allowance, resumed ? null : receipt, stream);
                                     var service = route == null ? null : route.enter(allowance);
                                     var origin = producer == null ? null : algorithms.enter(producer)) {
                                    checkOwner();
                                    account.checkPartition(phase);
                                    long before = stream == null ? 0 : account.turnTicks();
                                    value = partition.get();
                                    renew = stream != null && stream.renewable() && before != account.turnTicks()
                                            && visit.shouldYield() && account.remainingWork() > 0
                                            && account.remainingCompilationWork() > 0;
                                }
                                // Requeue only after releasing every thread-bound scope.
                                // No new future, reservation, grant against a competitor
                                // or parent wakeup on an ordinary slice boundary.
                                if (renew && stream.renewable()) {
                                    if (!resumed && receipt != null) receipt.set(0);
                                    resumed = true;
                                    if (owner.schedule(this)) return;
                                }
                                if (stream != null) stream.stopRenewals();
                                // A completed partition must have published its exclusive costs.
                                child.complete(value);
                            } catch (Throwable failure) {
                                if (stream != null) stream.stopRenewals();
                                owner.recordHardStop(account, failure);
                                child.completeExceptionally(failure);
                            } finally {
                                leave(start);
                            }
                        }

                        @Override
                        public void abandon() {
                            if (stream != null) stream.stopRenewals();
                            child.cancel(false);
                        }
                    })) {
                        if (stream != null) stream.stopRenewals();
                        child.cancel(false);
                    }
                } catch (RuntimeException rejected) {
                    if (stream != null) stream.stopRenewals();
                    child.completeExceptionally(rejected);
                } catch (Error failed) {
                    if (stream != null) stream.stopRenewals();
                    for (; i < size; i++) children.get(i).completeExceptionally(failed);
                    throw failed;
                }
            }
            return result;
        }

        /**
         * Retire an abandoned internal wave without blocking this worker. A
         * completed future only signals that the suppliers returned. A separate
         * completion callback can still be holding buffers when the owner wakes.
         * Join that callback to the same private drain as the suppliers.
         */
        void releaseAfter(CompletableFuture<?> batch, Runnable release) {
            batch = owner.releaseFence(batch);
            if (batch.isDone()) {
                if (owner.retiring) release.run();
                else releaseBuffers(release);
                return;
            }
            owner.track(batch.handle((ignored, failure) -> {
                releaseBuffers(release);
                return null;
            }));
        }

        private void releaseBuffers(Runnable release) {
            try { release.run(); }
            catch (RuntimeException | Error fault) { owner.recordReleaseFailure(account, fault); }
        }

        /** Workers claim bounded continuations from the same order queue; no nested pools or blocking joins. */
        public <R> CompletableFuture<List<R>> forkStealing(PlanningBudget.Phase phase, List<? extends Supplier<R>> partitions) {
            var tasks = snapshot(partitions, 2L * workers);
            if (tasks.size() <= workers) return fork(phase, tasks, Function.identity());
            var next = new AtomicInteger();
            var outputs = new java.util.concurrent.atomic.AtomicReferenceArray<R>(tasks.size());
            List<Supplier<Boolean>> runners = new ArrayList<>();
            for (int worker = 0; worker < workers; worker++) runners.add(() -> {
                Throwable failure = null;
                int id;
                while ((id = next.getAndIncrement()) < tasks.size()) {
                    try {
                        checkOwner();
                        account.checkPartition(phase);
                        outputs.set(id, tasks.get(id).get());
                    } catch (Throwable stopped) {
                        failure = stronger(failure, stopped);
                    }
                }
                // Publish the runner's failure through the same barrier as
                // failures before task acquisition (e.g. a worker checkpoint).
                if (failure != null) throw new CompletionException(cause(failure));
                return true;
            });
            return fork(phase, runners, ignored -> {
                List<R> values = new ArrayList<>();
                for (int id = 0; id < tasks.size(); id++) values.add(outputs.get(id));
                return Collections.unmodifiableList(values);
            });
        }
    }

    private long enter() {
        peakActive.accumulateAndGet(active.incrementAndGet(), Math::max);
        slices.incrementAndGet();
        return System.nanoTime();
    }

    private void leave(long started) {
        activeNanos.addAndGet(System.nanoTime() - started);
        active.decrementAndGet();
    }

    private final class Job<T> implements QueuedTask {

        private final Work<T> work;
        private final WorkerVisit progress = new WorkerVisit(stepsPerSlice, nanosPerSlice);
        private final PlanningBudget budget;
        private final PlanningBudget initial;
        // Bound once per independent request. FULL and ACYCLIC share a
        // request identity. Separate accounts remain caller-owned, but no
        // other job may retire them while this job or a child is using them.
        private final List<PlanningBudget> borrowed = new ArrayList<>();
        private final CompletableFuture<T> future = new CompletableFuture<>();
        private final AtomicBoolean queued = new AtomicBoolean();
        private CompletableFuture<Void> draining;
        private IdentityHashMap<CompletableFuture<?>, Wave> waves;
        private boolean parked, traceRoutes;
        // Until the cancellation listener is installed a concurrent close
        // may complete the ticket, but cannot yet withdraw the registration.
        private volatile boolean bound;
        private volatile boolean retiring;
        private final AtomicBoolean admissionReleased = new AtomicBoolean();

        private Job(Work<T> work, PlanningBudget budget, PlanningBudget bound) {
            this.work = work;
            this.budget = budget;
            initial = bound == null ? budget : bound;
        }

        private boolean owns(PlanningBudget account) {
            if (budget.sameRequest(account)) return true;
            for (var stage : borrowed) if (stage.sameRequest(account)) return true;
            return false;
        }

        private void claimStage(PlanningBudget account) {
            // Family identity prevents a competing admission. Only ledgers
            // we actually use may signal cancellation of this job.
            if (budget == account || initial == account || borrowed.contains(account)) return;
            synchronized (owners) {
                for (var job : owners) if (job != this && job.owns(account))
                    throw new IllegalStateException("Planning stage already owned");
                borrowed.add(account);
            }
            account.bindStage(budget);
        }

        public Job<?> owner() { return this; }

        // An explicit budget cancellation withdraws admission immediately.
        // Its public future can stay open until this visit and its children drain.
        private boolean withdrawn() {
            return future.isDone() || budget.explicitlyCancelled();
        }

        private synchronized boolean supplying() {
            return waves != null && !waves.isEmpty();
        }

        // Publish and withdraw under the same owner lock. A cancellation
        // during partition capture cannot refill the queue after withdrawal.
        private synchronized boolean schedule(QueuedTask task) {
            if (retiring || withdrawn()) return false;
            if (task == this && parked) tracePark(false);
            executor.execute(task);
            return true;
        }

        private void withdraw() {
            if (admissionReleased.get()) return;
            List<QueuedTask> abandoned = new ArrayList<>();
            synchronized (this) {
                if (queued.get() && executor.remove(this)) queued.set(false);
                if (draining != null && !draining.isDone()) {
                    for (var task : executor.getQueue().toArray()) {
                        if (task instanceof QueuedTask partition && partition.owner() == this &&
                                executor.remove(partition)) abandoned.add(partition);
                    }
                }
                releaseAdmission();
            }
            // Completion can invoke user code and drain callbacks. Never
            // invoke those while holding the queue or owner lock. Dequeued
            // work belongs to its running slice until the normal barrier.
            for (var partition : abandoned) partition.abandon();
            if (!queued.get()) retire(null);
        }

        private void enqueue() {
            if (future.isDone() || !queued.compareAndSet(false, true)) return;
            try {
                if (!schedule(this)) {
                    queued.set(false);
                    retire(null);
                }
            } catch (RuntimeException | Error rejected) {
                retire(rejected);
            }
        }

        @Override
        public void run() {
            if (future.isDone() || releaseStop != null) {
                retire(releaseStop);
                return;
            }
            long start = enter();
            boolean terminal = false;
            Throwable terminalFailure = null;
            CompletableFuture<?> waiting = null;
            try {
                // Work may finish from a cache without requesting a step.
                // A staged solve can own a different clock and still shares
                // the request's cancellation boundary.
                if (budget.requestCancelled()) throw new java.util.concurrent.CancellationException();
                var account = work.activeBudget();
                if (account == null) {
                    account = initial;
                    if (account != budget) budget.checkpoint();
                } else claimStage(account);
                if (withdrawn() || account != budget && account.requestCancelled())
                    throw new java.util.concurrent.CancellationException();
                try (var timing = account.work(account.phase());
                     var visit = progress.begin(account)) {
                    var transition = runCursor(new Slice(this, account, visit));
                    terminal = transition.finished();
                    waiting = transition.wake();
                    if (waiting != null) {
                        // advance() can switch accounts and park before another slice.
                        // Bind the new cancellation source before leaving the worker.
                        if (!withdrawn() && !waiting.isDone()) {
                            var parked = work.activeBudget();
                            if (parked != null && parked != account) {
                                claimStage(parked);
                                if (parked.requestCancelled()) throw new java.util.concurrent.CancellationException();
                            }
                        }
                    }
                }
            } catch (Throwable failure) {
                terminal = true;
                terminalFailure = failure;
            } finally {
                leave(start);
            }
            if (!terminal && waiting != null && !withdrawn() && releaseStop == null) {
                await(waiting);
                return;
            }
            if (terminal) {
                retire(terminalFailure);
                return;
            }
            queued.set(false);
            if (withdrawn() || releaseStop != null) retire(releaseStop);
            else enqueue();
        }

        private TaskTransition runCursor(Slice slice) {
            var visit = slice.visit;
            for (;;) {
                int before = visit.admissions();
                var transition = work.resume(slice);
                visit.resumed(transition.state());
                if (transition.state() == TaskState.WAITING) slice.checkContinuation();
                if (transition.state() != TaskState.RUNNABLE) return transition;
                // An atomic state change may not have needed a work permit.
                // Bound such chains by the same visit as charged transitions.
                boolean implicit = visit.admissions() == before;
                if (implicit) visit.admitted();
                if (visit.finished() || withdrawn() || releaseStop != null) return TaskTransition.YIELDED;
                var next = work.activeBudget();
                if (next != null && next != slice.account) return TaskTransition.YIELDED;
                if (implicit) {
                    slice.checkOwner();
                    slice.account.checkpoint();
                } else slice.checkContinuation();
            }
        }

        private enum WaitState { REGISTERING, ARMED, SIGNALLED }

        private void await(CompletableFuture<?> dependency) {
            // Callbacks can fire inline, even before a failing registration
            // returns. Keep exclusive ownership until registration has exited.
            // A parked dependency should not keep a cancelled job alive.
            var owner = new WeakReference<>(this);
            var state = new AtomicReference<>(WaitState.REGISTERING);
            try {
                tracePark(true);
                dependency.whenComplete((ignored, failure) -> {
                    if (state.getAndSet(WaitState.SIGNALLED) == WaitState.ARMED) {
                        var job = owner.get();
                        if (job != null) job.enqueue();
                    }
                });
            } catch (Throwable failed) {
                retire(failed);
                return;
            }
            queued.set(false);
            if (withdrawn() || releaseStop != null) retire(releaseStop);
            else if (!state.compareAndSet(WaitState.REGISTERING, WaitState.ARMED)) enqueue();
        }

        @Override
        public void abandon() {
            future.cancel(false);
            queued.set(false);
            retire(null);
        }

        // Keep the actual join private. Most forks replace an already joined
        // batch. If several overlap, cleanup must wait for *all* suppliers.
        private synchronized void track(CompletableFuture<Void> batch) {
            if (retiring) throw new java.util.concurrent.CancellationException();
            draining = draining == null || draining.isDone() ? batch : CompletableFuture.allOf(draining, batch);
        }

        // The fence entry also owns its removal callback. It carries no
        // ticket reference when algorithm metrics are disabled.
        private final class Wave implements BiConsumer<Void, Throwable> {
            final CompletableFuture<?> result;
            final CompletableFuture<Void> settled;
            final AnytimeQueue.Route trace;

            Wave(CompletableFuture<?> result, CompletableFuture<Void> settled, AnytimeQueue.Route trace) {
                this.result = result;
                this.settled = settled;
                this.trace = trace;
            }

            void dependency(boolean parked) {
                for (var at = trace; at != null; at = at.parent()) {
                    var probe = at.ticket().probe();
                    if (probe != null) probe.dependency(parked);
                }
            }

            @Override public void accept(Void ignored, Throwable failure) {
                synchronized (Job.this) {
                    waves.remove(result);
                    if (parked) dependency(false);
                }
            }
        }

        // A fork can be detached while its coordinator remains runnable.
        // Only a real park changes attribution. Never change eligibility
        // or scheduler service to account for a dependency.
        private synchronized void tracePark(boolean value) {
            if (parked == value) return;
            parked = value;
            if (traceRoutes) for (var wave : waves.values()) wave.dependency(value);
        }

        // A caller can cancel or complete the returned projection. Keep its
        // own drain addressable until settled, independently of other waves
        // that might need these buffers returned before they can finish.
        private synchronized void track(CompletableFuture<?> result, CompletableFuture<Void> drained,
                                        AnytimeQueue.Route trace) {
            var settled = CompletableFuture.allOf(drained, result);
            track(settled);
            if (settled.isDone()) return;
            if (waves == null) waves = new IdentityHashMap<>(1);
            var wave = new Wave(result, settled, trace);
            waves.put(result, wave);
            if (trace != null) traceRoutes = true;
            if (parked) wave.dependency(true);
            settled.whenComplete(wave);
        }

        private synchronized CompletableFuture<?> releaseFence(CompletableFuture<?> result) {
            var wave = waves == null ? null : waves.get(result);
            return wave == null ? result : wave.settled;
        }

        // Retirement can start before the owner observes its join. Only
        // hard stops cross that boundary; a child limit is local to its work.
        private volatile Throwable hardStop;
        private volatile Throwable releaseFailure;

        // A release callback has no dependent responsible for observing
        // its failure. A terminal signal must also wake an owner waiting
        // on unrelated work. Reuse the owner claim; never close a live
        // advance() or run a callback while holding the queue lock.
        private volatile Throwable releaseStop;

        private void recordReleaseFailure(PlanningBudget account, Throwable failure) {
            Throwable root = cause(failure);
            if (account.stoppedHere(root)) return;
            synchronized (this) {
                if (PlanRetention.severity(root) == 0) {
                    releaseFailure = stronger(releaseFailure, failure);
                    return;
                }
                releaseStop = stronger(releaseStop, root);
                // A sibling may be ahead of the coordinator in a single-worker
                // queue, or already running while the owner drains. Signal now.
                budget.stopWorkers();
                if (retiring || !queued.compareAndSet(false, true)) return;
            }
            retire(releaseStop);
        }

        private synchronized void recordHardStop(PlanningBudget account, Throwable failure) {
            Throwable root = cause(failure);
            // A superseded attempt still drains, but its own stop signal
            // has no authority over the replacement. Preserve real cancels.
            if (account.stoppedHere(root)) return;
            if (PlanRetention.severity(root) != 0)
                hardStop = stronger(hardStop, root);
        }

        private void retire(Throwable failure) {
            CompletableFuture<Void> pending;
            synchronized (this) {
                if (retiring) return;
                // Do not surrender the last slice before claiming its
                // terminal failure. A concurrent withdraw can retire an
                // unowned job but must not win over that failure.
                retiring = true;
                if (parked) tracePark(false);
                queued.set(false);
                pending = draining;
            }
            if (failure != null && !(cause(failure) instanceof PlanningBudget.Exhausted)) {
                if (cause(failure) instanceof PlanningFailure) {
                    if (pending != null && !pending.isDone()) budget.stopWorkers();
                } else budget.stopWorkers();
            }
            // Never wait on a worker: it may own the last queued partition.
            // Cancellation can release admission now, but not the workspace.
            if (pending != null && !pending.isDone())
                pending.whenComplete((ignored, error) -> dispose(failure));
            else dispose(failure);
        }

        // Explicit cancellation remains effective through publication,
        // including while inspecting a result or releasing resources. Do
        // not resample user callbacks or mask an initiating failure.
        private Throwable cancellationBoundary(Throwable failure) {
            if (!budget.explicitlyCancelled() || failure != null &&
                    !(cause(failure) instanceof PlanningBudget.Exhausted)) return failure;
            var cancelled = new java.util.concurrent.CancellationException();
            if (failure != null) cancelled.addSuppressed(failure);
            return cancelled;
        }

        private void dispose(Throwable failure) {
            // A non-limit owner fault cancels outstanding workers in
            // retire(). Their induced cancellation is secondary to the fault.
            // Preserve the release signal over cancellation it induced in advance().
            failure = stronger(releaseStop, failure);
            if (hardStop != null && (failure == null || cause(failure) instanceof PlanningBudget.Exhausted ||
                    PlanRetention.severity(hardStop) > 1)) failure = stronger(failure, hardStop);
            failure = cancellationBoundary(failure);
            // Both callbacks may inspect a verified sibling or retire its
            // model. Neither may race a supplier writing that state.
            T result = null;
            if (!future.isDone()) {
                try {
                    if (failure == null) result = work.result();
                } catch (Throwable failed) { failure = cancellationBoundary(failed); }
                if (cause(failure) instanceof PlanningBudget.Exhausted limit) {
                    try {
                        result = work.limited(limit);
                        failure = null;
                    } catch (Throwable failed) { failure = failed; }
                }
            }
            try {
                failure = cleanup(this, result, failure);
            } catch (Throwable cleanup) {
                failure = stronger(failure, cleanup);
            } finally {
                releaseAdmission();
            }
            failure = cancellationBoundary(failure);
            if (failure == null) future.complete(result);
            else future.completeExceptionally(failure);
        }

        private void releaseAdmission() {
            if (admissionReleased.compareAndSet(false, true)) {
                jobs.remove(this);
                admitted.decrementAndGet();
            }
        }
    }
}
