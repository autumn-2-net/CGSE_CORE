// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionException;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import java.util.function.Supplier;

/** Bounded FIFO work slices shared by orders and their parallel construction batches. */
public final class PlanningScheduler implements AutoCloseable {

    public interface Work<T> {

        boolean advance(Slice slice);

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

    private volatile boolean closed;
    private final int workers;
    private final int maxRequests;
    private final int stepsPerSlice;
    private final long nanosPerSlice;
    private final ExecutorService executor;
    private final Set<Job<?>> jobs = ConcurrentHashMap.newKeySet();
    private final AtomicInteger admitted = new AtomicInteger();
    private final AtomicInteger active = new AtomicInteger();
    private final AtomicInteger peakActive = new AtomicInteger();
    private final AtomicLong slices = new AtomicLong();
    private final AtomicLong activeNanos = new AtomicLong();

    public PlanningScheduler(int workers, int maxRequests, int stepsPerSlice, long nanosPerSlice) {
        if (workers <= 0 || maxRequests <= 0 || stepsPerSlice <= 0 || nanosPerSlice <= 0)
            throw new IllegalArgumentException("Invalid scheduling limits");
        this.workers = workers;
        this.maxRequests = maxRequests;
        this.stepsPerSlice = stepsPerSlice;
        this.nanosPerSlice = nanosPerSlice;
        var ids = new AtomicInteger();
        executor = new ThreadPoolExecutor(workers, workers, 0, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(Math.multiplyExact(maxRequests, workers + 1)), task -> {
                    Thread thread = new Thread(task, "GTL-Graph-Planner-" + ids.incrementAndGet());
                    thread.setDaemon(true);
                    return thread;
                }, new ThreadPoolExecutor.AbortPolicy());
    }

    public <T> CompletableFuture<T> submit(Work<T> work, PlanningBudget budget) {
        if (admitted.incrementAndGet() > maxRequests) {
            admitted.decrementAndGet();
            var refusal = new PlanningBudget.Exhausted(PlanningBudget.Limit.QUEUE_LIMIT);
            return CompletableFuture.failedFuture(cleanup(work, budget, refusal));
        }
        Job<T> job = new Job<>(work, budget);
        jobs.add(job);
        job.future.whenComplete((result, error) -> {
            if (error != null) budget.cancel();
            job.releaseAdmission();
            if (!job.queued.get()) job.retire(null);
        });
        // Register before checking the gate: a submission racing shutdown
        // is either visible in jobs or rejected here, including reentry via cancel.
        if (closed) job.retire(new RejectedExecutionException("Scheduler closed"));
        else job.enqueue();
        return job.future;
    }

    private static Throwable cleanup(Work<?> work, PlanningBudget budget, Throwable failure) {
        try { work.close(); }
        catch (Throwable cleanup) {
            if (failure == null) failure = cleanup;
            else if (failure != cleanup) failure.addSuppressed(cleanup);
        } finally { budget.closeMemory(); }
        return failure;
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

        void abandon();
    }

    public final class Slice {

        private final Job<?> owner;
        private final PlanningBudget account;
        private final long deadline;
        private final long workStarted;
        private int steps;

        private Slice(Job<?> owner, PlanningBudget account) {
            this.owner = owner;
            this.account = account;
            deadline = System.nanoTime() + nanosPerSlice;
            workStarted = account.threadWork();
        }

        private Slice(Slice parent, PlanningBudget account) {
            this.owner = parent.owner;
            this.account = account;
            deadline = parent.deadline;
            workStarted = account.threadWork();
        }

        /** Same queued request and cancellation ownership, independent solve account. */
        Slice withBudget(PlanningBudget account) {
            return this.account == account ? this : new Slice(this, account);
        }

        /** At least one bounded operation per slice; no tick gate or artificial sleep. */
        public boolean next() {
            return next(false);
        }

        public boolean nextCompilation() {
            return next(true);
        }

        /** The work charges its own step; only check cancellation and slice fairness here. */
        public boolean nextUncharged() {
            return next(false, false);
        }

        private boolean next(boolean compilation) {
            return next(compilation, true);
        }

        private boolean next(boolean compilation, boolean charge) {
            // An advance can perform many charged arithmetic operations. Count
            // their deterministic effort as well as continuation calls, so one
            // expensive order yields even before its wall-time slice expires.
            if (steps != 0 && (steps >= stepsPerSlice || account.threadWork() - workStarted >= stepsPerSlice ||
                    System.nanoTime() - deadline >= 0))
                return false;
            if (owner.future.isDone()) throw new java.util.concurrent.CancellationException();
            if (!charge) account.checkpoint();
            else if (compilation) account.compilationCheck();
            else account.check();
            steps++;
            return true;
        }

        public PlanningBudget budget() {
            return account;
        }

        public int parallelism() {
            return workers;
        }

        /** Private result buffers, merged in submission order. Never wait inside the pool. */
        public <R> CompletableFuture<List<R>> fork(List<? extends Supplier<R>> partitions) {
            return fork(PlanningBudget.Phase.BUILD, partitions);
        }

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
            int size = partitions.size();
            if (size > workers) throw new IllegalArgumentException("Too many parallel partitions");
            // Only immutable labels cross workers, never an active timing scope.
            var context = account.traceContext();
            var children = new ArrayList<CompletableFuture<R>>(size);
            for (int i = 0; i < size; i++) children.add(new CompletableFuture<>());
            // Register before submitting. A cancelled public future is not a
            // signal that the suppliers have dropped their working sets.
            var drained = CompletableFuture.allOf(children.toArray(CompletableFuture[]::new));
            var result = drained.thenApply(ignored -> project.apply(children.stream().map(CompletableFuture::join).toList()));
            // The public projection may be cancelled before the suppliers
            // exit. Conversely, close() must observe a settled projection
            // before releasing its own search buffers and global account.
            owner.track(CompletableFuture.allOf(drained, result));
            for (int i = 0; i < size; i++) {
                var child = children.get(i);
                try {
                    var partition = partitions.get(i);
                    executor.execute(new QueuedTask() {

                        @Override
                        public void run() {
                            long start = enter();
                            try {
                                R value;
                                try (var timing = account.work(phase); var costs = account.trace(context)) {
                                    if (owner.future.isDone()) throw new java.util.concurrent.CancellationException();
                                    account.checkpoint();
                                    value = partition.get();
                                }
                                // A completed partition must have published its exclusive costs.
                                child.complete(value);
                            } catch (Throwable failure) {
                                child.completeExceptionally(failure);
                            } finally {
                                leave(start);
                            }
                        }

                        @Override
                        public void abandon() {
                            child.cancel(false);
                        }
                    });
                } catch (RuntimeException rejected) {
                    child.completeExceptionally(rejected);
                } catch (Error failed) {
                    for (; i < size; i++) children.get(i).completeExceptionally(failed);
                    throw failed;
                }
            }
            return result;
        }

        /** Workers claim bounded continuations from the same order queue; no nested pools or blocking joins. */
        public <R> CompletableFuture<List<R>> forkStealing(PlanningBudget.Phase phase, List<? extends Supplier<R>> partitions) {
            var tasks = snapshot(partitions, 2L * workers);
            if (tasks.size() <= workers) return fork(phase, tasks, Function.identity());
            var next = new AtomicInteger();
            var outputs = new java.util.concurrent.atomic.AtomicReferenceArray<R>(tasks.size());
            var failure = new java.util.concurrent.atomic.AtomicReference<Throwable>();
            List<Supplier<Boolean>> runners = new ArrayList<>();
            for (int worker = 0; worker < workers; worker++) runners.add(() -> {
                int id;
                while ((id = next.getAndIncrement()) < tasks.size()) {
                    try {
                        account.checkpoint();
                        outputs.set(id, tasks.get(id).get());
                    } catch (Throwable stopped) {
                        failure.compareAndSet(null, stopped);
                    }
                }
                return true;
            });
            return fork(phase, runners, ignored -> {
                if (failure.get() != null) throw new CompletionException(failure.get());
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
        private final PlanningBudget budget;
        private final CompletableFuture<T> future = new CompletableFuture<>();
        private final AtomicBoolean queued = new AtomicBoolean();
        private CompletableFuture<Void> draining;
        private boolean retiring;
        private final AtomicBoolean admissionReleased = new AtomicBoolean();

        private Job(Work<T> work, PlanningBudget budget) {
            this.work = work;
            this.budget = budget;
        }

        private void enqueue() {
            if (future.isDone() || !queued.compareAndSet(false, true)) return;
            try {
                executor.execute(this);
            } catch (RuntimeException | Error rejected) {
                queued.set(false);
                retire(rejected);
            }
        }

        @Override
        public void run() {
            if (future.isDone()) {
                queued.set(false);
                retire(null);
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
                if (account == null) account = budget;
                try (var timing = account.work(account.phase())) {
                    terminal = work.advance(new Slice(this, account));
                    if (!terminal) waiting = work.waitingFor();
                }
            } catch (Throwable failure) {
                terminal = true;
                terminalFailure = failure;
            } finally {
                leave(start);
                queued.set(false);
            }
            if (terminal || future.isDone()) retire(terminalFailure);
            else if (waiting == null) enqueue();
            else await(waiting);
        }

        private void await(CompletableFuture<?> dependency) {
            // The jobs set owns live work. A stalled external dependency must
            // not pin a cancelled job. A failed registration also ends the job.
            var owner = new WeakReference<>(this);
            var signalled = new AtomicBoolean();
            try {
                dependency.whenComplete((ignored, failure) -> {
                    var job = owner.get();
                    if (job != null && signalled.compareAndSet(false, true)) job.enqueue();
                });
            } catch (Throwable failed) {
                if (signalled.compareAndSet(false, true)) retire(failed);
            }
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

        private static Throwable cause(Throwable failure) {
            while (failure instanceof CompletionException && failure.getCause() != null) failure = failure.getCause();
            return failure;
        }

        private void retire(Throwable failure) {
            CompletableFuture<Void> pending;
            synchronized (this) {
                if (retiring) return;
                retiring = true;
                pending = draining;
            }
            if (failure != null && !(cause(failure) instanceof PlanningBudget.Exhausted)) budget.cancel();
            // Never wait on a worker: it may own the last queued partition.
            // Cancellation can release admission now, but not the workspace.
            if (pending != null && !pending.isDone())
                pending.whenComplete((ignored, error) -> dispose(failure));
            else dispose(failure);
        }

        private void dispose(Throwable failure) {
            // Both callbacks may inspect a verified sibling or retire its
            // model. Neither may race a supplier writing that state.
            T result = null;
            if (!future.isDone()) {
                try {
                    if (failure == null) result = work.result();
                } catch (Throwable failed) { failure = failed; }
                if (cause(failure) instanceof PlanningBudget.Exhausted limit) {
                    try {
                        result = work.limited(limit);
                        failure = null;
                    } catch (Throwable failed) { failure = failed; }
                }
            }
            var closed = cleanup(work, budget, failure);
            releaseAdmission();
            // Public completion still follows both drains. A failed close is
            // secondary only for a verified result from an engine publisher.
            if (failure == null && cause(closed) instanceof RuntimeException fault &&
                    !(fault instanceof java.util.concurrent.CancellationException) &&
                    PlanRetention.published(work, result)) {
                PlanRetention.secondaryFailure(budget, "cleanup", fault);
            } else failure = closed;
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
