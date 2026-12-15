// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.PriorityQueue;
import java.util.function.IntUnaryOperator;

/**
 * Deterministic physical host for comparing the two real graph backends. A push
 * at t occupies one provider slot until returns at t + duration, before dispatch
 * on that tick. Only a real receipt credits the independent inventory ledger.
 */
final class JitMachineSimulation implements GraphJobRuntime.Adapter<String> {
    record Provider(String name, int slots, long maxBatch, IntUnaryOperator duration, int onlineAt) {
        Provider {
            if (slots < 1 || maxBatch < 1) throw new IllegalArgumentException("invalid provider capacity");
        }

        Provider(String name, int duration) {
            this(name, 1, 1, n -> duration, 0);
        }
    }

    record Machine(int first, int finish, long busy, long idle, int peak, int pushes, int probes) {}

    record Result(int ticks, long dispatches, long checks, int peakFlights, int partialGrants,
                  int reordered, Map<String, Machine> machines, Map<String, Long> refunds) {}

    private static final class Pool {
        final Provider provider;
        int first = -1, finish, active, peak, pushes, probes;
        long busy;

        Pool(Provider provider) {
            this.provider = provider;
        }

        Machine metrics() {
            long idle = (long) (finish - first) * provider.slots() - busy;
            return new Machine(first, finish, busy, idle, peak, pushes, probes);
        }
    }

    private record Flight(int due, int sequence, Pool pool, Map<String, Long> outputs) {}

    private final PriorityQueue<Flight> flights = new PriorityQueue<>(
            Comparator.comparingInt(Flight::due).thenComparingInt(Flight::sequence));
    private final Map<String, Pool> pools = new LinkedHashMap<>();
    private final Map<String, Pool> routes = new LinkedHashMap<>();
    private final Map<String, Long> stock, waiting = new LinkedHashMap<>(), refunds = new LinkedHashMap<>();
    private final Map<String, Long> runsByRecipe = new LinkedHashMap<>();
    private GraphJobRuntime<String> job;
    private int now, pushes, partial, peakFlights, reordered, lastReturned;
    private long delivered, grant;
    private String authorized;

    JitMachineSimulation(GraphPlan<String> plan, GraphJobRuntime.Backend backend, Map<String, Provider> providers) {
        job = new GraphJobRuntime<>(plan, plan.initial(), Map.of(), Map.of(), backend);
        stock = new LinkedHashMap<>(plan.initial());
        for (String id : plan.recipes().keySet()) {
            var provider = providers.get(id);
            var pool = pools.computeIfAbsent(provider.name(), k -> new Pool(provider));
            check(pool.provider.equals(provider), "inconsistent shared provider " + provider.name());
            routes.put(id, pool);
        }
    }

    Result run(int budget, int maxTicks, int restoreAt) {
        long checks = 0, dispatches = 0;
        var worker = new ArrayDeque<Runnable>();
        for (now = 0; !job.finished() && now <= maxTicks; now++) {
            if (now == restoreAt) {
                check(!flights.isEmpty(), "restore must exercise outstanding returns");
                checks += job.checks();
                dispatches += job.dispatches();
                var backend = job.backend();
                job = new GraphJobRuntime<>(job.snapshot());
                check(job.backend() == backend, "backend changed on restore");
                verifyAccounts();
            }
            while (!flights.isEmpty() && flights.peek().due() == now) complete(flights.remove());
            // One owner pump per tick, with a deterministic worker between ticks.
            if (job.backend() == GraphJobRuntime.Backend.JIT_GRAPH) job.requestJitTemplate(worker::add, true);
            int before = pushes;
            authorized = null;
            int sent = job.tick(this, now, budget, () -> 0L);
            check(sent == pushes - before && sent <= budget, "dispatch budget");
            // Copying every accepted count on every tick is quadratic on deep lines.
            // Keep full audits at reload and completion, plus every tick for small fixtures.
            if (routes.size() <= 64 || job.finished()) verifyAccounts();
            else for (String key : job.drainChangedKeys()) {
                check(stock.getOrDefault(key, 0L) == job.held(key), "owned inventory mismatch");
                check(waiting.getOrDefault(key, 0L) == job.waiting(key), "in-flight output mismatch");
            }
            while (!worker.isEmpty()) worker.remove().run();
            check(job.state() != GraphJobRuntime.State.NEEDS_ATTENTION, "unexpected stop " + job.reason());
        }
        check(job.state() == GraphJobRuntime.State.COMPLETED, "timeout " + job.reason());
        check(restoreAt < now, "restore never reached");
        check(delivered == job.plan().amount() && flights.isEmpty() && stock.isEmpty(), "incomplete settlement");
        check(job.plan().patternTimes().equals(runsByRecipe), "incorrect recipe counts");
        check(dispatches + job.dispatches() == pushes, "dispatch counter");
        var metrics = new LinkedHashMap<String, Machine>();
        pools.forEach((name, pool) -> metrics.put(name, pool.metrics()));
        return new Result(now - 1, pushes, checks + job.checks(), peakFlights, partial, reordered, metrics, refunds);
    }

    public long capacity(GraphRecipe<String> recipe, long requested) {
        var pool = routes.get(recipe.id());
        pool.probes++;
        authorized = recipe.id();
        var p = pool.provider;
        grant = now < p.onlineAt() || pool.active == p.slots() ? 0 : Math.min(requested, p.maxBatch());
        if (grant > 0 && grant < requested) partial++;
        return grant;
    }

    public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
        var pool = routes.get(recipe.id());
        check(recipe.id().equals(authorized) && runs > 0 && runs <= grant, "invalid grant");
        authorized = null;
        check(pool.active < pool.provider.slots() && now >= pool.provider.onlineAt(), "provider unavailable");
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
        int duration = pool.provider.duration().applyAsInt(++pool.pushes);
        check(duration >= 0, "negative delay");
        if (pool.first < 0) pool.first = now;
        pool.busy += duration;
        pool.peak = Math.max(pool.peak, ++pool.active);
        var flight = new Flight(now + duration, ++pushes, pool, outputs);
        if (duration == 0) complete(flight);
        else flights.add(flight);
        peakFlights = Math.max(peakFlights, flights.size());
        return GraphJobRuntime.Outcome.ACCEPTED;
    }

    private void complete(Flight flight) {
        if (flight.sequence() < lastReturned) reordered++;
        lastReturned = Math.max(lastReturned, flight.sequence());
        flight.pool().active--;
        flight.pool().finish = now;
        flight.outputs().forEach((key, count) -> {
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
