// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Supplier;

/**
 * Per-order dependencies. A specification is an identity token for one
 * immutable problem, including its proof scope. Names select providers,
 * never identify data. Retain the specification to join an existing job.
 *
 * Jobs have no independent queue weight. A caller lends its admission to
 * the deepest runnable dependency. In particular a waiting composite is
 * not dispatched in order to poll its child. Never run code under the
 * dependency lock, including close() and completion listeners.
 */
final class AlgorithmRequests {
    interface Task<T> extends AutoCloseable {
        boolean step();
        T result();
        @Override void close();
    }

    record Provider<T>(PlanningBudget owner, String id, Supplier<? extends Task<T>> open) {
        Provider {
            Objects.requireNonNull(owner);
            Objects.requireNonNull(id);
            Objects.requireNonNull(open);
        }
    }

    /** Only interchangeable providers with the same result contract belong
     * in a capability. An unavailable provider conveys no negative evidence. */
    record Capability<T>(String id, List<Provider<T>> choices) {
        Capability {
            Objects.requireNonNull(id);
            choices = List.copyOf(choices);
        }
    }

    private final PlanningBudget budget;
    private final IdentityHashMap<Provider<?>, Job<?>> live = new IdentityHashMap<>();
    private boolean closed;

    // Map entry, dependency and factory. Leases are charged separately. Solver storage is
    // accounted by the cursor, and stays charged until its last reader exits.
    private static final long JOB_BYTES = 384;
    private static final long LEASE_BYTES = 64;

    AlgorithmRequests(PlanningBudget budget) {
        this.budget = budget;
    }

    <T> Handle<T> request(Capability<T> capability) {
        if (budget.algorithmEnabled(capability.id())) {
            for (var provider : capability.choices())
                if (budget.algorithmEnabled(provider.id())) return request(provider);
        }
        return new Handle<>(null);
    }

    <T> Handle<T> request(Provider<T> provider) {
        if (provider.owner() != budget) throw new IllegalArgumentException("Cross-order algorithm request");
        if (!budget.algorithmEnabled(provider.id()) || !budget.tryReserveSpare(LEASE_BYTES))
            return new Handle<>(null);
        long unused = LEASE_BYTES;
        try {
            // Cancellation polling can call the host. Keep both reservations
            // outside the dependency lock, including on a racing first join.
            while (true) {
                synchronized (this) {
                    if (closed) throw new IllegalStateException("Order retired");
                    @SuppressWarnings("unchecked")
                    Job<T> job = (Job<T>) live.get(provider);
                    if (job == null && unused > LEASE_BYTES) {
                        job = new Job<>(provider);
                        live.put(provider, job);
                        unused -= JOB_BYTES;
                    }
                    if (job != null) {
                        job.readers++;
                        unused -= LEASE_BYTES;
                        return new Handle<>(job);
                    }
                }
                if (!budget.tryReserveSpare(JOB_BYTES)) return new Handle<>(null);
                unused += JOB_BYTES;
            }
        } finally {
            if (unused != 0) budget.release(unused);
        }
    }

    final class Handle<T> implements AutoCloseable {
        private final Job<T> job;
        private boolean released;

        private Handle(Job<T> job) { this.job = job; }

        boolean admitted() { return job != null; }

        // Read only after the owning scheduler has drained this group.
        // A stopped producer has no report to promote to a conclusion.
        boolean answered() {
            synchronized (AlgorithmRequests.this) {
                checkOpen();
                return job != null && job.done && job.failure == null;
            }
        }

        // A donated leaf follows the normal await chain. Never spin on a
        // provider which another worker owns or on a control-only transition.
        void serve(AnytimeQueue.Ticket sponsor, PlanningWave.Exchange exchange) {
            long start = budget.turnTicks();
            try {
                while (!exchange.changed()) {
                    long before = budget.turnTicks();
                    if (step(exchange)) {
                        exchange.requestOwner();
                        break;
                    }
                    if (budget.turnTicks() == before || budget.yieldRequested()) break;
                }
            } finally {
                sponsor.account(budget.turnTicks() - start);
            }
        }

        /** Inside another job this operation records an await and returns
         * immediately. The caller must suspend as soon as it sees false. */
        boolean step() { return step(null); }

        private boolean step(PlanningWave.Exchange exchange) {
            var worker = budget.measuredWorker();
            Job<?> leaf;
            synchronized (AlgorithmRequests.this) {
                checkOpen();
                if (job == null || job.completed()) return true;
                var parent = worker.request;
                if (parent != null) {
                    if (parent.waiting != null) throw new IllegalStateException("Suspend after await");
                    for (Job<?> p = job; p != null; p = p.waiting)
                        if (p == parent) throw new IllegalStateException("Cyclic algorithm request");
                    parent.waiting = job;
                    return false;
                }
                leaf = runnable(job);
                if (leaf.running) return false;
                leaf.running = true;
                leaf.waiting = null;
            }
            leaf.run(worker, exchange);
            synchronized (AlgorithmRequests.this) {
                return job.completed();
            }
        }

        /** A shared leaf can be leased to a different worker. Subscribe
         * atomically with observing it busy, without blocking either lane. */
        CompletableFuture<Void> ready() {
            synchronized (AlgorithmRequests.this) {
                checkOpen();
                if (job != null && !job.done) {
                    var leaf = runnable(job);
                    if (leaf.running) {
                        if (leaf.signal == null) leaf.signal = new CompletableFuture<>();
                        return leaf.signal.copy();
                    }
                }
                return CompletableFuture.completedFuture(null);
            }
        }

        /** Donate this admission through the normal scheduler. The returned
         * stage is the join point, not a new order or a new work allowance. */
        CompletableFuture<Boolean> dispatch(PlanningScheduler.Slice slice) {
            if (slice.budget() != budget || budget.measuredWorker().request != null)
                throw new IllegalArgumentException("Dispatch requires the owning order's slice");
            return slice.<Boolean>fork(budget.phase(), List.of(this::step)).thenApply(batch -> batch.get(0));
        }

        T result() {
            synchronized (AlgorithmRequests.this) {
                checkOpen();
                if (job == null) return null;
                if (!job.completed()) throw new IllegalStateException("Pending algorithm request");
                return job.value;
            }
        }

        private void checkOpen() {
            if (released || closed) throw new IllegalStateException("Retired algorithm request");
        }

        @Override public void close() {
            boolean dispose;
            synchronized (AlgorithmRequests.this) {
                if (released || closed) return;
                released = true;
                if (job == null) return;
                dispose = --job.readers == 0 && !job.running;
                if (dispose) live.remove(job.provider);
            }
            budget.release(LEASE_BYTES);
            if (dispose) job.dispose();
        }
    }

    private static Job<?> runnable(Job<?> node) {
        while (!node.running && node.waiting != null && !node.waiting.done) node = node.waiting;
        return node;
    }

    final class Job<T> {
        private final Provider<T> provider;
        private final AlgorithmTrace.Probe probe;
        private Task<T> task;
        private T value;
        private Throwable failure;
        private Job<?> waiting;
        private CompletableFuture<Void> signal;
        private int readers;
        private boolean running, done;

        Job(Provider<T> provider) {
            this.provider = provider;
            probe = budget.tracingAlgorithms() ? budget.traceAlgorithms().register(provider.id()) : null;
        }

        private boolean completed() {
            if (!done) return false;
            if (failure instanceof RuntimeException runtime) throw runtime;
            if (failure instanceof Error error) throw error;
            return true;
        }

        private void run(WorkerWork worker, PlanningWave.Exchange exchange) {
            worker.request = this;
            worker.requestTurn = worker.turn;
            boolean finished = false;
            long start = worker.serviceTicks();
            try (var observation = probe == null ? null : budget.traceAlgorithms().enter(probe)) {
                budget.checkpoint();
                if (task == null) {
                    task = Objects.requireNonNull(provider.open().get());
                    if (worker.serviceTicks() != start && budget.yieldRequested()) return;
                }
                // Keep a private leaf lease while it performs real work.
                // An await always releases it before acquiring a dependency.
                do {
                    long mark = exchange == null ? 0 : worker.turnTicks();
                    if (task.step()) {
                        if (waiting != null) throw new IllegalStateException("Completed while waiting");
                        value = task.result();
                        finished = true;
                        break;
                    }
                    if (exchange == null || waiting != null || worker.turnTicks() == mark) break;
                } while (!exchange.changed() && !budget.yieldRequested());
            } catch (RuntimeException | Error error) {
                failure = error;
                finished = true;
                throw error;
            } finally {
                worker.request = null;
                worker.requestTurn = null;
                boolean dispose;
                CompletableFuture<Void> wake;
                synchronized (AlgorithmRequests.this) {
                    running = false;
                    done = finished;
                    dispose = readers == 0;
                    if (dispose) live.remove(provider);
                    wake = signal;
                    signal = null;
                    if (probe != null) {
                        probe.service(worker.serviceTicks() - start);
                        probe.pending(!done && !dispose, waiting == null);
                    }
                }
                if (wake != null) wake.complete(null);
                if (dispose) dispose();
            }
        }

        private void dispose() {
            if (probe != null) probe.pending(false, false);
            try {
                if (task != null) task.close();
            } finally {
                task = null;
                budget.release(JOB_BYTES);
            }
        }
    }

    /** Called once by the account owner after workers exit. A premature
     * drain is an invariant violation and must leave all leases live. A
     * faulty cursor, on the other hand, cannot strand its siblings. */
    Throwable drain() {
        List<Job<?>> rest;
        synchronized (this) {
            if (closed) return null;
            if (live.isEmpty()) { closed = true; return null; }
            rest = new ArrayList<>(live.values());
            for (var job : rest)
                if (job.running) throw new IllegalStateException("Undrained request");
            closed = true;
            live.clear();
        }
        Throwable failure = null;
        for (var job : rest) {
            budget.release(job.readers * LEASE_BYTES);
            try {
                job.dispose();
            } catch (RuntimeException | Error fault) {
                if (failure == null) failure = fault;
                else if (PlanRetention.severity(fault) > PlanRetention.severity(failure)) {
                    fault.addSuppressed(failure);
                    failure = fault;
                } else if (fault != failure) failure.addSuppressed(fault);
            }
        }
        return failure;
    }
}
