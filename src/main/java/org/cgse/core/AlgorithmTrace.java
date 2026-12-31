// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.ref.ReferenceQueue;
import java.lang.ref.WeakReference;
import java.util.*;
import java.util.concurrent.atomic.LongAdder;

/**
 * Optional instance accounting. Marks are local to a call, never a continuation.
 * A probe has no back pointer to a ticket, its key, a worker, or the solution.
 */
final class AlgorithmTrace {
    private final PlanningBudget budget;
    private final long start = System.nanoTime();
    private final List<Probe> services = new ArrayList<>();
    private final Map<String, Probe> inline = new HashMap<>();
    private final LongAdder selections = new LongAdder(), selectionNanos = new LongAdder();
    private final List<AlgorithmMetrics.Adoption> history = new ArrayList<>();
    private final ReferenceQueue<Object> retired = new ReferenceQueue<>();
    private final Map<Identity, Probe> sources = new HashMap<>();
    private long sequence, stopped;
    private boolean sealed;

    AlgorithmTrace(PlanningBudget budget) { this.budget = budget; }

    // Comparing candidates by value can traverse the graph and conflate two producers.
    private static final class Identity extends WeakReference<Object> {
        private final int hash;

        Identity(Object object, ReferenceQueue<Object> queue) {
            super(object, queue);
            hash = System.identityHashCode(object);
        }

        @Override public int hashCode() { return hash; }

        @Override public boolean equals(Object other) {
            if (this == other) return true;
            Object x = get();
            return x != null && other instanceof Identity key && key.refersTo(x);
        }
    }

    private synchronized Probe inline(String name) {
        return inline.computeIfAbsent(name, key -> {
            Probe service = new Probe(key, 0);
            services.add(service);
            return service;
        });
    }

    synchronized Probe register(String name) {
        Probe service = new Probe(name, ++sequence);
        services.add(service);
        return service;
    }

    void selection(long before) {
        selectionNanos.add(System.nanoTime() - before);
        selections.increment();
    }

    private Probe producer(String name) {
        for (Scope scope = budget.currentAlgorithm(); scope != null; scope = scope.parent)
            if (name == null || name.equals(scope.owner.name)) return scope.owner;
        return inline(name == null ? "runtime.direct" : name);
    }

    private Probe find(Object value) {
        if (value == null) return null;
        var origin = sources.get(new Identity(value, null));
        if (origin == null && value instanceof GraphPlan<?> plan && plan.steps() != null)
            return sources.get(new Identity(plan.steps(), null));
        return origin;
    }

    private void remember(Object value, Probe owner) {
        for (var ref = retired.poll(); ref != null; ref = retired.poll()) sources.remove(ref);
        if (value != null && owner != null) sources.put(new Identity(value, retired), owner);
    }

    // Only the first publication creates an event. Hand-offs retain the
    // producer by identity (including mapped vectors through inherit).
    // This is atomic across workers; equal independent vectors still count.
    synchronized void produced(Object value, Probe probe) {
        if (find(value) != null) return;
        var owner = probe != null ? probe : currentProbe();
        if (owner == null) return;
        remember(value, owner);
        owner.event(AlgorithmEvent.CANDIDATE);
    }

    synchronized void attribute(Object value, Probe probe) {
        remember(value, probe != null ? probe : producer(null));
    }

    synchronized void attribute(Object value, String name) {
        if (name == null || value == null) return;
        var old = find(value);
        if (old == null || !old.name.equals(name)) remember(value, producer(name));
    }

    synchronized void inherit(Object to, Object from) {
        remember(to, find(from));
    }

    synchronized String source(Object value) {
        var owner = find(value);
        return owner == null ? null : owner.name;
    }

    synchronized void publication(long channel, PlanningSnapshot<?> report, boolean improved, boolean newProof) {
        if (!improved && !newProof) return;
        var plan = report.plan();
        var origin = improved ? find(plan) : null;
        if (origin == null) origin = producer(null);
        long elapsed = System.nanoTime() - start;
        long search = budget.searchWork(), compile = budget.compilationWork();
        if (improved) origin.verified(search, compile, elapsed);
        history.add(new AlgorithmMetrics.Adoption(channel, report.revision(), improved, newProof,
                origin.name, origin.id, elapsed, search, compile,
                plan == null ? report.requestedAmount() : plan.amount(), plan != null && plan.feasible(),
                report.originalInfeasible(), plan == null ? null : plan.result()));
    }

    Probe currentProbe() {
        var active = budget.currentAlgorithm();
        return active == null ? null : active.owner;
    }

    Scope enter(String name) { return enter(producer(name)); }

    Scope enter(Probe probe) {
        // A second label for the running instance must preserve its visit
        // peak and dispatch count. Distinct tickets can share a name.
        return currentProbe() == probe ? null : new Scope(probe);
    }

    void event(AlgorithmEvent event) {
        producer(null).event(event);
    }

    /** Mutable counters are private to a probe or to the snapshot reducer. */
    private static final class Totals {
        long search, compilation, auxiliary, relay, cpu, active, queued, waiting, dispatches;
        long refusedSearch, refusedCompilation;
        long peakVisit, peakRequest, firstSearch = -1, firstCompilation = -1, firstNanos = -1;
        double service;
        final long[] events = new long[AlgorithmEvent.values().length];

        void first(long search, long compilation, long nanos) {
            if (nanos >= 0 && (firstNanos < 0 || nanos < firstNanos)) {
                firstSearch = search;
                firstCompilation = compilation;
                firstNanos = nanos;
            }
        }

        void sum(Totals more) {
            search += more.search;
            compilation += more.compilation;
            refusedSearch += more.refusedSearch;
            refusedCompilation += more.refusedCompilation;
            auxiliary += more.auxiliary;
            relay += more.relay;
            service += more.service;
            cpu = cpu < 0 || more.cpu < 0 ? -1 : cpu + more.cpu;
            active += more.active;
            queued += more.queued;
            waiting += more.waiting;
            dispatches += more.dispatches;
            peakVisit = Math.max(peakVisit, more.peakVisit);
            peakRequest = Math.max(peakRequest, more.peakRequest);
            first(more.firstSearch, more.firstCompilation, more.firstNanos);
            for (int i = 0; i < events.length; i++) events[i] += more.events[i];
        }

        AlgorithmMetrics.Usage freeze() {
            var counters = new EnumMap<AlgorithmEvent, Long>(AlgorithmEvent.class);
            for (var event : AlgorithmEvent.values())
                if (events[event.ordinal()] != 0) counters.put(event, events[event.ordinal()]);
            return new AlgorithmMetrics.Usage(search, compilation, refusedSearch, refusedCompilation,
                    auxiliary, relay, service, cpu, active, queued,
                    waiting, dispatches, peakVisit, peakRequest, firstSearch, firstCompilation, firstNanos,
                    Map.copyOf(counters));
        }
    }

    /** Sleep intervals and service are recorded at the ticket, not in worker-local scopes. */
    static final class Probe {
        final String name;
        final long id;
        private final Totals totals = new Totals();
        private long since;
        private boolean runnable, pending;
        private int dependencies;

        Probe(String name, long id) {
            this.name = name;
            this.id = id;
            if (id != 0) pending(true, true);
        }

        private void interval(long now, Totals dest) {
            if (!pending) return;
            // A concurrent snapshot may have sampled time just before a transition.
            long delta = Math.max(0, now - since);
            if (runnable && dependencies == 0) dest.queued += delta;
            else dest.waiting += delta;
        }

        // A ticket can appear on several overlapping donation routes.
        // Its coordinator cannot issue a ready visit while parked on them.
        synchronized void dependency(boolean parked) {
            long now = System.nanoTime();
            interval(now, totals);
            since = now;
            dependencies += parked ? 1 : -1;
        }

        synchronized void pending(boolean value, boolean ready) {
            if (pending == value && (!value || runnable == ready)) return;
            long now = System.nanoTime();
            interval(now, totals);
            since = now;
            pending = value;
            runnable = ready;
        }

        synchronized void service(double ticks) { totals.service += ticks; }
        synchronized void event(AlgorithmEvent event) { totals.events[event.ordinal()]++; }
        synchronized void verified(long search, long compilation, long nanos) {
            totals.first(search, compilation, nanos);
        }

        synchronized void finish(Scope call) {
            totals.search += call.search;
            totals.compilation += call.compilation;
            totals.refusedSearch += call.refusedSearch;
            totals.refusedCompilation += call.refusedCompilation;
            totals.auxiliary += call.auxiliary;
            totals.relay += call.relay;
            totals.cpu = call.cpu < 0 || totals.cpu < 0 ? -1 : totals.cpu + call.cpu;
            totals.active += call.active;
            totals.dispatches++;
            totals.peakVisit = Math.max(totals.peakVisit, call.peakVisit);
            totals.peakRequest = Math.max(totals.peakRequest, call.peakRequest);
        }

        synchronized Totals read(long now) {
            var result = new Totals();
            result.sum(totals);
            interval(now, result);
            return result;
        }
    }

    synchronized void seal() {
        if (sealed) return;
        stopped = System.nanoTime();
        sealed = true;
        for (var ref = retired.poll(); ref != null; ref = retired.poll()) sources.remove(ref);
    }

    synchronized AlgorithmMetrics snapshot(WorkLedger search, WorkLedger compilation) {
        var byName = new TreeMap<String, Totals>();
        var rows = new ArrayList<AlgorithmMetrics.Instance>(services.size());
        for (Probe probe : services) {
            var usage = probe.read(sealed ? stopped : System.nanoTime());
            byName.computeIfAbsent(probe.name, k -> new Totals()).sum(usage);
            rows.add(new AlgorithmMetrics.Instance(probe.name, probe.id, usage.freeze()));
        }
        var totals = new TreeMap<String, AlgorithmMetrics.Usage>();
        byName.forEach((key, value) -> totals.put(key, value.freeze()));
        // Sample request clocks after the services. A concurrently closing visit
        // must not make its already recorded cost larger than the clock sample.
        return AlgorithmMetrics.capture(search, compilation, selections.sum(), selectionNanos.sum(),
                Collections.unmodifiableMap(totals), List.copyOf(rows), List.copyOf(history));
    }

    /**
     * Pause the parent's observation on entry. A donation starts from the
     * receiving worker's own marks, even when it happens to run inline.
     */
    final class Scope implements AutoCloseable {
        private final Probe owner;
        private final Scope parent = budget.currentAlgorithm();
        private long startSearch, startCompilation, startAuxiliary, startRelay, startCpu, startActive;
        private long search, compilation, auxiliary, relay, cpu, active;
        private long retained, peakVisit, peakRequest;
        private long refusedSearch, refusedCompilation;

        void refused(long ticks, boolean compile) {
            if (compile) refusedCompilation += ticks;
            else refusedSearch += ticks;
        }

        String name() { return owner.name; }

        private Scope(Probe owner) {
            this.owner = owner;
            if (parent != null) parent.pause();
            budget.currentAlgorithm(this);
            peakRequest = budget.reservedBytes();
            resume();
        }

        void memory(long delta, long request) {
            // A child or worker may have disposed an earlier reservation.
            // Bound the carried amount by the actual pre-operation balance
            // before adding the new allocation, including near Long.MAX_VALUE.
            long before = request - delta;
            retained = Math.max(0, Math.min(retained, before) + delta);
            peakVisit = Math.max(peakVisit, retained);
            peakRequest = Math.max(peakRequest, Math.max(before, request));
        }

        private void resume() {
            var worker = budget.measuredWorker();
            startSearch = worker.searchTicks;
            startCompilation = worker.compilationTicks;
            startAuxiliary = worker.auxiliaryServiceTicks();
            startRelay = worker.relayTicks;
            startCpu = PlanningBudget.cpuNow();
            startActive = System.nanoTime();
        }

        private void pause() {
            active += System.nanoTime() - startActive;
            long now = PlanningBudget.cpuNow();
            cpu = cpu < 0 || startCpu < 0 || now < startCpu ? -1 : cpu + (now - startCpu);
            var worker = budget.measuredWorker();
            search += worker.searchTicks - startSearch;
            compilation += worker.compilationTicks - startCompilation;
            auxiliary += worker.auxiliaryServiceTicks() - startAuxiliary;
            relay += worker.relayTicks - startRelay;
        }

        @Override public void close() {
            if (budget.currentAlgorithm() != this) throw new IllegalStateException("Foreign algorithm scope");
            pause();
            budget.currentAlgorithm(parent);
            owner.finish(this);
            if (parent != null) parent.resume();
        }
    }
}
