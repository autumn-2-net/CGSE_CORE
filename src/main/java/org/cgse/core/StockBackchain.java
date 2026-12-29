// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/**
 * Sparse backwards construction on a stock-rich feedback graph. If a suffix
 * needs d units of a key, prepending n firings with debit a and credit b
 * gives max(a, d-n*(b-a)) for b>=a and max(b,d)+n*(a-b) otherwise.
 *
 * Several downstream uses can raise the same opening after its first
 * expansion. Collect them in a later pass. Stop guessing on a stagnant
 * frontier. Only a completely funded word can leave this search, and the
 * caller still checks it against the full startup and production contract.
 */
final class StockBackchain<K> implements AutoCloseable {
    private final class Debt {
        final K key;
        final long have;
        long amount;
        // First consumer and a later co-product credit on the tentative
        // word. They guide admission only, never change a physical debit.
        Debt consumer, returnFrom;
        long returned;
        int expanded;
        boolean queued;
        Debt(K key) {
            this.key = key;
            have = available(key);
        }
    }

    private final GraphCompiler<K> compiler;
    private final Map<K, Long> stock;
    private final K target;
    private final int width;
    private final PlanningBudget budget;
    private final Map<K, Debt> need = new HashMap<>();
    private Deque<Debt> pending = new ArrayDeque<>(), deferred = new ArrayDeque<>();
    private final Deque<PlanStep> path = new ArrayDeque<>();
    private final Map<String, GraphRecipe<K>> selected = new LinkedHashMap<>();
    private long remaining, memory;
    private int pass = 1, previousWidth, previousSources;
    private boolean funded;

    // One cursor per active scan. Even a single very wide recipe or family
    // must leave opportunities for cancellation and worker migration.
    private Debt current, ancestor, refund;
    private Iterator<GraphRecipe<K>> sources;
    private Iterator<Map.Entry<K, Long>> pricing, inputs, outputs;
    private GraphRecipe<K> source, chosen, upstream;
    private long deficit, gain, count, paid, runs, best, requested;

    StockBackchain(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                   CatalystPolicy policy, PlanningBudget budget) {
        this.compiler = compiler;
        this.stock = stock;
        this.target = target;
        width = policy.parallelism();
        this.budget = budget;
        var root = new Debt(target);
        need.put(target, root);
        root.amount = amount;
        root.queued = true;
        pending.add(root);
        if (reserve(1536)) remaining = budget.remainingWork() / 8;
    }

    private boolean reserve(long bytes) {
        if (!budget.tryReserveSpare(bytes)) return false;
        memory += bytes;
        return true;
    }

    private long available(K key) {
        return target.equals(key) ? 0 : stock.getOrDefault(key, 0L);
    }

    boolean step() {
        for (int i = 0; i < 64; i++) {
            if (current == null && pending.isEmpty()) {
                if (deferred.isEmpty()) {
                    funded = true;
                    return true;
                }
                if (deferred.size() >= previousWidth && selected.size() == previousSources) return true;
                previousWidth = deferred.size();
                previousSources = selected.size();
                var empty = pending;
                pending = deferred;
                deferred = empty;
                pass++;
            }
            if (remaining <= 0) return true;
            budget.check();
            remaining--;
            if (!advance()) return true;
        }
        return false;
    }

    private boolean advance() {
        if (ancestor != null) {
            // A co-product in a sibling dependency is ordinary supply. A
            // later refund along this very demand path can instead finance
            // repeated firings. Let the period solver price the opening.
            if (ancestor == refund) return false;
            ancestor = ancestor.consumer;
        } else if (current == null) {
            Debt next = pending.removeFirst();
            next.queued = false;
            deficit = next.amount - next.have;
            if (deficit <= 0) return true;
            current = next;
            sources = compiler.producers(current.key).iterator();
            chosen = upstream = null;
            best = 0;
        } else if (inputs != null) {
            var in = inputs.next();
            if (!prepend(in.getKey(), in.getValue(), chosen.outputs().getOrDefault(in.getKey(), 0L))) return false;
            if (!inputs.hasNext()) inputs = null;
        } else if (outputs != null) {
            var out = outputs.next();
            K k = out.getKey();
            if (!chosen.inputs().containsKey(k) && !prepend(k, 0, out.getValue())) return false;
            if (!outputs.hasNext()) {
                outputs = null;
                selected.put(chosen.id(), chosen);
                path.addFirst(new PlanStep.Batch(chosen.id(), runs));
                current = null;
            }
        } else if (pricing != null) {
            var input = pricing.next();
            K key = input.getKey();
            long debit = input.getValue(), credit = source.outputs().getOrDefault(key, 0L);
            Debt obligation = need.get(key);
            long have = obligation == null ? available(key) : obligation.have;
            if (debit > credit) {
                long free = have - Math.max(credit, obligation == null ? 0 : obligation.amount);
                paid = Math.min(paid, free / (debit - credit));
            } else if (have < debit) paid = 0;
            if (paid <= 0 || !pricing.hasNext()) price();
        } else if (best < deficit && sources.hasNext()) {
            source = sources.next();
            if (source.inputs().containsKey(target)) return true;
            gain = source.outputs().getOrDefault(current.key, 0L) - source.inputs().getOrDefault(current.key, 0L);
            if (gain <= 0) return true;
            count = (deficit - 1) / gain + 1;
            if (upstream == null) {
                upstream = source;
                requested = count;
            }
            paid = count;
            pricing = source.inputs().entrySet().iterator();
            if (!pricing.hasNext()) price();
        } else {
            if (chosen == null) {
                if (upstream == null) return false;
                chosen = upstream;
                runs = requested;
                current.expanded = pass;
            }
            if (!reserve(256)) return false;
            if (!chosen.inputs().isEmpty()) inputs = chosen.inputs().entrySet().iterator();
            outputs = chosen.outputs().entrySet().iterator();
        }
        return true;
    }

    private void price() {
        pricing = null;
        if (paid <= 0) return;
        // Partial output is strictly smaller than the requested deficit.
        long supply = paid == count ? deficit : paid * gain;
        if (supply > best) {
            best = supply;
            chosen = source;
            runs = paid;
        }
    }

    private boolean prepend(K key, long debit, long credit) {
        Debt debt = need.get(key);
        if (debt == null) {
            if (!reserve(224)) return false;
            need.put(key, debt = new Debt(key));
        }
        long value = debt.amount;
        // Follow first demands only: every link points strictly backwards
        // in discovery order, even after the same key has been paid again.
        if (debit > 0 && debt.consumer == null) debt.consumer = current;
        if (credit >= debit) {
            if (debit == 0 && value == 0 && debt != current) {
                debt.returnFrom = current;
                debt.returned = credit > Long.MAX_VALUE / runs ? Long.MAX_VALUE : credit * runs;
            }
            long increase = credit - debit;
            value = Math.max(debit, increase > value / runs ? 0 : value - runs * increase);
        } else {
            value = Math.max(value, credit);
            long loss = debit - credit;
            if (loss > (Long.MAX_VALUE - value) / runs) return false;
            value += loss * runs;
            if (value > debit && value <= debt.returned &&
                    (value > debt.have || (value - 1) / debit >= width)) {
                ancestor = current;
                refund = debt.returnFrom;
            }
        }
        debt.amount = value;
        if (value > debt.have && !debt.queued) {
            (debt.expanded == pass ? deferred : pending).addLast(debt);
            debt.queued = true;
        }
        return true;
    }

    boolean funded() { return funded; }
    PlanStep steps() { return new PlanStep.Sequence(List.copyOf(path)); }
    Map<String, GraphRecipe<K>> recipes() { return selected; }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
