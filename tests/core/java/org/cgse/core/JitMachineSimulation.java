// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.TreeMap;
import java.util.concurrent.Executor;
import java.util.function.IntUnaryOperator;
import java.util.function.LongSupplier;

import org.cgse.core.GraphJobRuntime.JitTemplateMetrics;

/**
 * Deterministic physical host for comparing the two real graph backends. A push
 * at t occupies one provider slot until returns at t + duration, before dispatch
 * on that tick. Only a real receipt credits the independent inventory ledger.
 */
final class JitMachineSimulation implements GraphJobRuntime.Adapter<String> {
    enum Pump { BEFORE, AFTER, OFF }

    /** Routes with the same name share slots and availability. The batch limit and
     * processing time belong to the recipe. Duration receives the pool's push number. */
    record Provider(String name, int slots, long maxBatch, IntUnaryOperator duration, int onlineAt) {
        Provider {
            if (slots < 1 || maxBatch < 1) throw new IllegalArgumentException("invalid provider capacity");
        }

        Provider(String name, int duration) {
            this(name, 1, 1, n -> duration, 0);
        }
    }

    record Machine(int first, int finish, long busy, long idle, int peak, int pushes, int probes) {}
    record Dispatch(int tick, String recipe, long runs, int duration) {}

    /**
     * Synthetic nanoseconds per logical owner tick (including idle ticks), scheduler check,
     * capacity call, push, returned key and template task. Only operations inside dispatch
     * spend its time slice. Delayed receipts precede the slice and workers run between ticks.
     */
    record Costs(long tickNanos, long checkNanos, long probeNanos, long dispatchNanos,
                 long receiptNanos, long workerNanos) {
        static final Costs ZERO = new Costs(0, 0, 0, 0, 0, 0);

        Costs {
            if (tickNanos < 0 || checkNanos < 0 || probeNanos < 0 || dispatchNanos < 0 ||
                    receiptNanos < 0 || workerNanos < 0) throw new IllegalArgumentException("negative cost");
        }

        long ownerNanos(long ticks, long checks, long probes, long pushes, long receipts) {
            long nanos = Math.addExact(Math.multiplyExact(tickNanos, ticks), Math.multiplyExact(checkNanos, checks));
            nanos = Math.addExact(nanos, Math.multiplyExact(probeNanos, probes));
            nanos = Math.addExact(nanos, Math.multiplyExact(dispatchNanos, pushes));
            return Math.addExact(nanos, Math.multiplyExact(receiptNanos, receipts));
        }
    }

    record Result(int ticks, long dispatches, long checks, int peakFlights, int partialGrants,
                  int reordered, Map<String, Machine> machines, Map<String, Long> refunds,
                  long probes, long receipts, long workerTasks, long ownerNanos, long workerNanos,
                  JitTemplateMetrics templates, long skippedTicks) {
        // Dispatch at tick zero is included even for an order with zero elapsed ticks.
        long executedTicks() { return ticks + 1L - skippedTicks; }
    }

    private static final class Pool {
        final Provider provider;
        final Object token = new Object();
        int bindings;
        int first = -1, finish, active, peak, pushes, probes;
        long busy;
        private TreeMap<Integer, Integer> capacity;
        private int measuredAt;
        private long idleSlots;

        Pool(Provider provider) {
            this.provider = provider;
        }

        int slots(int tick) {
            if (capacity == null) return provider.slots();
            var bound = capacity.floorEntry(tick);
            return bound == null ? provider.slots() : bound.getValue();
        }

        // Integrate at flight boundaries, including changes skipped by the
        // event clock. A slot taken offline drains its original owner first.
        void measure(int tick) {
            if (capacity == null) return;
            if (first < 0) measuredAt = tick;
            while (measuredAt < tick) {
                var change = capacity.higherKey(measuredAt);
                int end = change == null ? tick : Math.min(change, tick);
                idleSlots += (long) (end - measuredAt) * Math.max(0, slots(measuredAt) - active);
                measuredAt = end;
            }
        }

        Machine metrics() {
            long idle = capacity == null ? (long) (finish - first) * provider.slots() - busy : idleSlots;
            return new Machine(first, finish, busy, idle, peak, pushes, probes);
        }
    }

    private record Route(Pool pool, Provider provider) {}
    private record Flight(long due, int sequence, Pool pool, Map<String, Long> outputs) {}
    private record Task(long due, Runnable action) {}

    private final PriorityQueue<Flight> flights = new PriorityQueue<>(
            Comparator.comparingLong(Flight::due).thenComparingInt(Flight::sequence));
    private final Map<String, Pool> pools = new LinkedHashMap<>();
    private final Map<String, Route> routes = new LinkedHashMap<>();
    private List<Dispatch> trace;
    private Meter meter;

    /** Observe receipts, host probes, dispatch and worker admission separately from
     * independent account checks, checkpointing and simulated worker execution. */
    interface Meter {
        void start();
        void stop();
    }

    void measure(Meter meter) { this.meter = meter; }
    private final Map<String, Long> stock, waiting = new LinkedHashMap<>(), refunds = new LinkedHashMap<>();
    private final Map<String, Long> runsByRecipe = new LinkedHashMap<>();
    private GraphJobRuntime<String> job;
    private int now, pushes, partial, peakFlights, reordered, lastReturned;
    private long delivered, grant, probes, receipts;
    private String authorized;

    JitMachineSimulation(GraphPlan<String> plan, GraphJobRuntime.Backend backend, Map<String, Provider> providers) {
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        stock = new LinkedHashMap<>(plan.initial());
        for (String id : plan.recipes().keySet()) {
            var provider = providers.get(id);
            var pool = pools.computeIfAbsent(provider.name(), k -> new Pool(provider));
            check(pool.provider.slots() == provider.slots() && pool.provider.onlineAt() == provider.onlineAt(),
                    "inconsistent shared provider " + provider.name());
            routes.put(id, new Route(pool, provider));
            pool.bindings++;
        }
    }

    /** Physical slot count from this tick onward until the next change. */
    void slotsAt(String provider, int tick, int slots) {
        var pool = pools.get(provider);
        if (pool == null || tick < 0 || slots < 0 || slots > pool.provider.slots() || probes != 0)
            throw new IllegalArgumentException("invalid capacity change");
        if (pool.capacity == null) pool.capacity = new TreeMap<>();
        pool.capacity.put(tick, slots);
    }

    /** Opt in before running a small fixture. Large simulations retain no per-push log. */
    List<Dispatch> traceDispatches() {
        if (trace == null) trace = new ArrayList<>();
        return trace;
    }

    Result run(int budget, int maxTicks, int restoreAt) {
        return run(budget, maxTicks, restoreAt, false, Costs.ZERO);
    }

    Result run(int budget, int maxTicks, int restoreAt, boolean fastForward, Costs costs) {
        return run(budget, maxTicks, restoreAt, fastForward, costs, Pump.BEFORE, 0);
    }

    /** A task submitted on tick t runs after dispatch and the owner pump on t + workerDelay. */
    Result run(int budget, int maxTicks, int restoreAt, boolean fastForward, Costs costs, Pump pump, int workerDelay) {
        return run(budget, maxTicks, restoreAt, fastForward, costs, pump, workerDelay, 1);
    }

    /** Logical slots model host admission. No sleeping or OS scheduling affects simulated return times. */
    Result run(int budget, int maxTicks, int restoreAt, boolean fastForward, Costs costs, Pump pump, int workerDelay,
               int workers) {
        if (budget <= 0 || maxTicks < 0 || workerDelay < 0 || workers < 1)
            throw new IllegalArgumentException("invalid simulation budget");
        long checks = 0, dispatches = 0, skipped = 0, tasks = 0;
        var templates = new JitTemplateMetrics(0, 0, 0, 0, 0, 0, 0);
        // Only differences within the same tick matter for the dispatch deadline.
        LongSupplier clock = () -> costs.ownerNanos(0, job.checks(), probes, pushes, receipts);
        var worker = new ArrayDeque<Task>();
        Executor enqueue = action -> worker.addLast(new Task((long) now + workerDelay, action));
        while (!job.finished()) {
            if (now == restoreAt) {
                check(!flights.isEmpty(), "restore must exercise outstanding returns");
                checks += job.checks();
                dispatches += job.dispatches();
                var backend = job.backend();
                var saved = job.snapshot();
                job.disableJitTemplates();
                templates = job.jitTemplateMetrics();
                job = new GraphJobRuntime<>(saved);
                check(job.backend() == backend, "backend changed on restore");
                verifyAccounts();
            }
            if (meter != null) meter.start();
            while (!flights.isEmpty() && flights.peek().due() == now) complete(flights.remove());
            boolean jit = job.backend() == GraphJobRuntime.Backend.JIT_GRAPH;
            if (jit && pump == Pump.BEFORE) admit(enqueue, workers - worker.size());
            int before = pushes;
            authorized = null;
            int sent = job.tick(this, now, budget, clock);
            check(sent == pushes - before && sent <= budget, "dispatch budget");
            if (jit && pump == Pump.AFTER) admit(enqueue, workers - worker.size());
            if (meter != null) meter.stop();
            // Copying every accepted count on every tick is quadratic on deep lines.
            // Keep full audits at reload and completion, plus every tick for small fixtures.
            if (routes.size() <= 64 || job.finished()) verifyAccounts();
            else for (String key : job.drainChangedKeys()) {
                check(stock.getOrDefault(key, 0L) == job.held(key), "owned inventory mismatch");
                check(waiting.getOrDefault(key, 0L) == job.waiting(key), "in-flight output mismatch");
            }
            while (!worker.isEmpty() && worker.peekFirst().due() == now) {
                worker.removeFirst().action().run();
                tasks++;
            }
            check(job.state() != GraphJobRuntime.State.NEEDS_ATTENTION, "unexpected stop " + job.reason());
            if (job.finished() || now == maxTicks) break;
            if (fastForward) {
                // Online status is sampled only on a capacity call. Receipts and reloads
                // can change the runtime independently and must each get a real tick.
                long limit = restoreAt > now ? Math.min(restoreAt, maxTicks) : maxTicks;
                if (!flights.isEmpty()) limit = Math.min(limit, flights.peek().due());
                if (!worker.isEmpty()) limit = Math.min(limit, worker.peekFirst().due());
                long idle = job.skipIdleTicks(now, limit);
                check(idle >= 0 && now + idle < limit, "skipped external event");
                skipped += idle;
                now += Math.toIntExact(idle);
            }
            now++;
        }
        check(job.state() == GraphJobRuntime.State.COMPLETED, "timeout " + job.reason());
        check(restoreAt <= now, "restore never reached");
        check(delivered == job.plan().amount() && flights.isEmpty() && stock.isEmpty(), "incomplete settlement");
        check(job.plan().patternTimes().equals(runsByRecipe), "incorrect recipe counts");
        check(dispatches + job.dispatches() == pushes, "dispatch counter");
        var metrics = new LinkedHashMap<String, Machine>();
        pools.forEach((name, pool) -> metrics.put(name, pool.metrics()));
        checks += job.checks();
        var current = job.jitTemplateMetrics();
        templates = new JitTemplateMetrics(templates.submitted() + current.submitted(),
                templates.installed() + current.installed(), templates.applied() + current.applied(),
                templates.regrouped() + current.regrouped(), templates.discarded() + current.discarded(),
                templates.rejected() + current.rejected(), templates.failed() + current.failed());
        return new Result(now, pushes, checks, peakFlights, partial, reordered, metrics, refunds,
                probes, receipts, tasks, costs.ownerNanos(now + 1L, checks, probes, pushes, receipts),
                Math.multiplyExact(costs.workerNanos(), tasks), templates, skipped);
    }

    private void admit(Executor enqueue, int free) {
        for (int i = 0; i < free; i++) if (!job.requestJitTemplate(enqueue, true)) break;
    }

    // Also compiled against the old engine for the historical control.
    public Object providerPool() {
        var pool = routes.get(authorized).pool();
        return pool.bindings > 1 && now >= pool.provider.onlineAt() ? pool.token : null;
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        var route = routes.get(recipe.id());
        var pool = route.pool();
        pool.probes++;
        probes++;
        authorized = recipe.id();
        var p = route.provider();
        grant = now < p.onlineAt() || pool.active >= pool.slots(now) ? 0 : Math.min(requested, p.maxBatch());
        if (grant > 0 && grant < requested) partial++;
        return grant;
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        var route = routes.get(recipe.id());
        var pool = route.pool();
        check(recipe.id().equals(authorized) && runs > 0 && runs <= grant, "invalid grant");
        authorized = null;
        check(pool.active < pool.slots(now) && now >= pool.provider.onlineAt(), "provider unavailable");
        pool.measure(now);
        var payment = new LinkedHashMap<String, Long>();
        for (var slot : recipe.slots()) {
            if (!slot.reusable()) payment.merge(slot.key(), slot.amount() * (slot.configuration() ? 1 : runs), Long::sum);
        }
        check(payment.equals(inputs), "incorrect payment " + inputs);
        payment.forEach((key, count) -> debit(stock, key, count));
        recipe.reusableInputs().forEach((key, count) -> check(stock.getOrDefault(key, 0L) >= count, "missing token"));
        var outputs = new LinkedHashMap<>(recipe.outputs());
        recipe.reusableInputs().forEach((key, count) -> debit(outputs, key, count));
        outputs.replaceAll((key, count) -> count * runs);
        outputs.forEach((key, count) -> waiting.merge(key, count, Long::sum));
        runsByRecipe.merge(recipe.id(), runs, Long::sum);
        int duration = route.provider().duration().applyAsInt(++pool.pushes);
        check(duration >= 0, "negative delay");
        if (trace != null) trace.add(new Dispatch(now, recipe.id(), runs, duration));
        if (pool.first < 0) pool.first = now;
        pool.busy += duration;
        pool.peak = Math.max(pool.peak, ++pool.active);
        var flight = new Flight((long) now + duration, ++pushes, pool, outputs);
        if (duration == 0) complete(flight);
        else flights.add(flight);
        peakFlights = Math.max(peakFlights, flights.size());
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    private void complete(Flight flight) {
        if (flight.sequence() < lastReturned) reordered++;
        lastReturned = Math.max(lastReturned, flight.sequence());
        flight.pool().measure(now);
        flight.pool().active--;
        flight.pool().finish = now;
        flight.outputs().forEach((key, count) -> {
            receipts++;
            debit(waiting, key, count);
            check(job.accept(key, count, false) == count, "unexpected receipt " + key);
            stock.merge(key, count, Long::sum);
        });
    }

    public long deliver(String key, long amount) {
        check(job.plan().target().equals(key), "wrong target");
        debit(stock, key, amount);
        delivered += amount;
        return amount;
    }

    public long refund(String key, long amount) {
        debit(stock, key, amount);
        refunds.merge(key, amount, Long::sum);
        return amount;
    }

    private void debit(Map<String, Long> ledger, String key, long amount) {
        long left = ledger.getOrDefault(key, 0L) - amount;
        check(left >= 0 && amount > 0, "unfunded transfer " + key);
        if (left == 0) ledger.remove(key);
        else ledger.put(key, left);
    }

    private void verifyAccounts() {
        check(stock.equals(job.owned()), "owned inventory mismatch");
        check(waiting.equals(job.expected()), "in-flight output mismatch");
        check(runsByRecipe.equals(job.committedRuns()), "accepted runs mismatch");
    }

    private void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(job.backend() + " tick " + now + " " + detail);
    }
}
