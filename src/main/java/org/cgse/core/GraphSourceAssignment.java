// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.function.Predicate;

/** One resumable backward walk over source ordinals. At most one producer
 * is scored per visit. A private ranking never removes a canonical source. */
final class GraphSourceAssignment<K> implements AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final K target;
    private final long amount;
    private final Map<K, Long> stock, seeds;
    private final Iterator<K> seedKeys;
    private final Predicate<K> leaf;
    private final Set<String> excluded;
    private final Map<K, Set<String>> tried;
    private final Map<K, GraphRecipe<K>> hints;
    private final boolean force, byCost, batches;
    private final PlanningBudget budget;
    private final Map<K, Long> demand = new HashMap<>();
    private final Deque<K> pending = new ArrayDeque<>();
    private final Map<K, Integer> choices = new LinkedHashMap<>();
    private K key;
    private long memory, needed, runs;
    private GraphRecipe<K> chosen, hint, option;
    private GraphSourceRanking.Score best;
    private GraphSourceRanking.Scoring<K> scoring;
    private final GraphSourceRanking.Inputs<K> inputs = new GraphSourceRanking.Inputs<>();
    private Set<String> skipped;
    private Iterator<GraphRecipe<K>> producers;
    private int index, ordinal;
    private boolean multipleSources, done, failed;

    GraphSourceAssignment(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock,
                          Set<K> seedKeys, Map<K, Long> seeds, Predicate<K> leaf, Set<String> excluded,
                          Map<K, Set<String>> tried, Map<K, GraphRecipe<K>> hints,
                          boolean force, boolean byCost, boolean batches, PlanningBudget budget) {
        this.compiler = compiler;
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.seedKeys = seedKeys.iterator();
        this.seeds = seeds;
        this.leaf = leaf;
        this.excluded = excluded;
        this.tried = tried;
        this.hints = hints;
        this.force = force;
        this.byCost = byCost;
        this.batches = batches;
        this.budget = budget;
    }

    boolean step(GraphSourceRanking<K> ranking) {
        if (done) return true;
        if (inputs.hasNext()) return expand();
        if (option != null) {
            // A sibling can retire the labels while this cursor is parked.
            // Keep the same eligible ordinal for the unranked fallback.
            if (ranking == null) {
                budget.checkpoint();
                scoring.reset();
            }
            return consider(ranking);
        }
        // No final debit to observe the exhausted worklist. A first visit
        // still has to admit the target, even with no pending keys yet.
        if (memory != 0 && producers == null && pending.isEmpty() && !seedKeys.hasNext()) {
            budget.checkpoint();
            return done = true;
        }
        budget.charge(1);
        if (memory == 0 && !require(target, amount)) return done = true;
        if (seedKeys.hasNext()) {
            K next = seedKeys.next();
            if (!require(next, seeds.getOrDefault(next, 1L))) return done = true;
            return false;
        }
        if (producers == null) {
            key = pending.removeFirst();
            if (leaf.test(key)) return false;
            var sources = compiler.producers(key);
            multipleSources |= sources.size() > 1;
            needed = Math.max(1, demand.get(key) - (force && target.equals(key) ? 0 : stock.getOrDefault(key, 0L)));
            producers = sources.iterator();
            index = ordinal = 0;
            chosen = null;
            best = null;
            hint = hints.get(key);
            skipped = tried.getOrDefault(key, Set.of());
        }
        if (producers.hasNext()) {
            var source = producers.next();
            if (excluded.contains(source.id())) return false;
            int current = index++;
            if (skipped.contains(source.id())) return false;
            if (source == hint) {
                chosen = source;
                ordinal = current;
            } else {
                option = source;
                if (ranking != null) {
                    if (scoring == null) scoring = new GraphSourceRanking.Scoring<>();
                    scoring.start(key, option, byCost, needed, batches);
                    if (!source.inputs().isEmpty() && budget.yieldRequested()) return false;
                }
                return consider(ranking);
            }
        }
        return select();
    }

    private boolean consider(GraphSourceRanking<K> ranking) {
        if (ranking != null) {
            var score = scoring.step(ranking);
            if (score == null) return false;
            if (best == null || score.compareTo(best) < 0) {
                best = score;
                chosen = option;
                ordinal = index - 1;
            }
            option = null;
            return false;
        }
        if (chosen == null) {
            chosen = option;
            ordinal = index - 1;
        }
        option = null;
        if (hint != null) return false;
        return select();
    }

    private boolean select() {
        producers = null;
        if (chosen == null) return false;
        if (ordinal != 0) choices.put(key, ordinal);
        long output = Math.max(1, chosen.executionOutputs().getOrDefault(key, 0L) - chosen.inputs().getOrDefault(key, 0L));
        runs = needed / output + (needed % output == 0 ? 0 : 1);
        inputs.start(chosen);
        if (inputs.hasNext() && budget.yieldRequested()) return false;
        return expand();
    }

    private boolean expand() {
        boolean resumed = inputs.key != null;
        while (inputs.hasNext()) {
            budget.charge(1);
            inputs.next();
            // Saturation only ranks sources. The model and physical replay use exact amounts.
            long estimate = runs > Long.MAX_VALUE / inputs.amount ? Long.MAX_VALUE : runs * inputs.amount;
            if (!require(inputs.key, estimate)) return done = true;
            if (inputs.pause(budget, resumed)) return false;
            resumed = false;
        }
        inputs.reset();
        return false;
    }

    private boolean require(K next, long count) {
        if (!demand.containsKey(next)) {
            if (!budget.tryReserve(320)) { failed = true; return false; }
            memory += 320;
            pending.addLast(next);
        }
        demand.merge(next, count, Math::max);
        return true;
    }

    boolean multipleSources() { return multipleSources; }

    Map<K, Integer> result() { return done && !failed ? choices : null; }

    long bytes() { return memory; }

    @Override public void close() {
        if (scoring != null) scoring.reset();
        inputs.reset();
        option = null;
        budget.release(memory);
        memory = 0;
        done = true;
    }
}
