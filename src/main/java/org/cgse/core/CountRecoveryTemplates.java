// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Completed private-seam programs owned by one immutable catalog. Never caches a solve result. */
final class CountRecoveryTemplates<K> {

    private static final long MAX_WEIGHT = 32768;
    private static final long PREPARATION_BYTES = 128L * MAX_WEIGHT;

    static final class Template<K> {

        final List<GraphRecipe<K>> sources, recipes, retained;
        final Map<String, PlanStep> bodies;
        final Set<K> goals, external;
        final long weight;
        final GraphMode mode;
        final List<GraphRecipe<K>> verification;
        private GraphCompiler<K> completeCompiler, retainedCompiler;

        Template(RecipeCountModel<K> model, List<GraphRecipe<K>> recipes, List<GraphRecipe<K>> retained,
                 Map<String, PlanStep> bodies, Set<K> goals, long weight) {
            sources = List.copyOf(model.recipes);
            this.recipes = List.copyOf(recipes);
            this.retained = List.copyOf(retained);
            this.bodies = Collections.unmodifiableMap(new LinkedHashMap<>(bodies));
            this.goals = goals;
            external = Set.copyOf(model.external);
            this.weight = weight;
            mode = model.graphMode;
            verification = model.verificationRecipes;
        }

        boolean sameDomain(RecipeCountModel<K> model) {
            return mode == model.graphMode && verification == model.verificationRecipes;
        }

        boolean owns(Collection<GraphRecipe<K>> view) { return view == recipes || view == retained; }

        synchronized GraphCompiler<K> compiler(Collection<GraphRecipe<K>> view) {
            return view == recipes ? completeCompiler : view == retained ? retainedCompiler : null;
        }

        synchronized void remember(Collection<GraphRecipe<K>> view, GraphCompiler<K> compiler) {
            // Concurrent requests build privately and publish only a complete
            // paid index. A later finisher cannot replace an active compiler.
            if (view == recipes) {
                if (completeCompiler == null) completeCompiler = compiler;
            } else if (view == retained && retainedCompiler == null) retainedCompiler = compiler;
        }

        synchronized void collect(List<GraphCompiler<?>> compilers) {
            if (completeCompiler != null) compilers.add(completeCompiler);
            if (retainedCompiler != null) compilers.add(retainedCompiler);
        }
    }

    private final List<Template<K>> templates = new ArrayList<>();
    private boolean requested, reusable, preparing;
    private long weight;
    private long hits, misses, evictions;

    record CacheMetrics(GraphCompiler.CacheEntry entry, GraphCompiler.CacheEntry preparation,
                        List<GraphCompiler<?>> compilers) {}

    synchronized CacheMetrics cacheMetrics() {
        List<GraphCompiler<?>> compilers = new ArrayList<>();
        for (var template : templates) template.collect(compilers);
        return new CacheMetrics(new GraphCompiler.CacheEntry(templates.size(), weight, 128L * weight, hits, misses, evictions),
                new GraphCompiler.CacheEntry(preparing ? 1 : 0, 0, preparing ? PREPARATION_BYTES : 0, 0, 0, 0), List.copyOf(compilers));
    }

    synchronized Match match(RecipeCountModel<K> model) {
        reusable |= requested;
        requested = true;
        return new Match(model, List.copyOf(templates));
    }

    /** Match an immutable snapshot without holding the catalog while yielding or polling cancellation. */
    final class Match {
        private final RecipeCountModel<K> model;
        private final List<Template<K>> snapshot;
        private Iterator<Map.Entry<K, BigInteger>> goals;
        private Iterator<K> external;
        private int slot, position, missingGoals;
        private Template<K> candidate;
        private boolean done;

        private Match(RecipeCountModel<K> model, List<Template<K>> snapshot) {
            this.model = model;
            this.snapshot = snapshot;
        }

        boolean step() {
            if (done) return true;
            try {
                return advance();
            } catch (RuntimeException failure) {
                model.budget.failedLookup("count_recovery_cache", failure);
                candidate = null;
                return complete();
            }
        }

        private boolean advance() {
            do {
                model.budget.cacheScan();
                if (candidate == null) {
                    if (slot == snapshot.size()) return complete();
                    var value = snapshot.get(slot++);
                    if (!value.sameDomain(model) ||
                            value.sources.size() != model.recipes.size() || value.goals.size() > model.goals.size() ||
                            value.external.size() != model.external.size()) continue;
                    candidate = value;
                    // Compare the positive goal set and supply set one key at
                    // a time, without constructing an unbounded lookup set.
                    goals = model.goals.entrySet().iterator();
                    missingGoals = value.goals.size();
                    external = model.external.iterator();
                    position = value.sources == model.recipes ? value.sources.size() : 0;
                } else if (goals.hasNext()) {
                    var goal = goals.next();
                    if (goal.getValue().signum() == 0) continue;
                    if (!candidate.goals.contains(goal.getKey())) candidate = null;
                    else missingGoals--;
                } else if (missingGoals != 0) {
                    candidate = null;
                } else if (external.hasNext()) {
                    if (!candidate.external.contains(external.next())) candidate = null;
                } else if (position < candidate.sources.size()) {
                    // Same ids or net columns do not establish equal binding and configuration semantics.
                    if (candidate.sources.get(position) != model.recipes.get(position)) candidate = null;
                    position++;
                } else return complete();
            } while (model.budget.continueTurn());
            return false;
        }

        Template<K> result() {
            if (!done) throw new IllegalStateException("Incomplete template match");
            return candidate;
        }

        private boolean complete() {
            synchronized (CountRecoveryTemplates.this) {
                if (candidate == null) misses++;
                else {
                    // Eviction cannot invalidate this snapshot or resurrect its entry.
                    if (templates.remove(candidate)) templates.add(0, candidate);
                    hits++;
                }
            }
            done = true;
            return true;
        }
    }

    Template<K> remember(RecipeCountModel<K> model, Collection<GraphRecipe<K>> recipes,
                         Collection<GraphRecipe<K>> retained, Map<String, PlanStep> bodies) {
        if (recipes.isEmpty()) return null;
        synchronized (this) {
            if (!reusable || preparing) return null;
            preparing = true;
        }
        Template<K> value = null;
        try {
            value = prepare(model, recipes, retained, bodies);
            return value;
        } finally {
            synchronized (this) {
                preparing = false;
                if (value != null) {
                    templates.add(0, value);
                    weight += value.weight;
                    // Each entry also owns up to two child compiler caches.
                    // Bound their number separately from the shared structural weight.
                    while (templates.size() > 8 || weight > MAX_WEIGHT) {
                        weight -= templates.remove(templates.size() - 1).weight;
                        evictions++;
                    }
                }
            }
        }
    }

    private Template<K> prepare(RecipeCountModel<K> model, Collection<GraphRecipe<K>> recipes,
                                Collection<GraphRecipe<K>> retained, Map<String, PlanStep> bodies) {
        // One bounded independent workspace per catalog. Discovery is
        // current-order work, matching is a read and these copies are writes.
        long size = (long) model.recipes.size() + recipes.size() + retained.size() + 4L * bodies.size()
                + model.goals.size() + model.external.size();
        if (size > MAX_WEIGHT || !model.budget.tryCacheScan((int) size)) return null;
        for (var recipe : recipes) {
            long ports = recipe.inputs().size() + (long) recipe.outputs().size();
            size += ports;
            if (size > MAX_WEIGHT || !model.budget.tryCacheScan(1)) return null;
        }
        var complete = List.copyOf(recipes);
        var kept = List.copyOf(retained);
        if (complete.equals(kept)) kept = complete;
        else for (var recipe : kept) {
            int outputs = recipe.executionOutputs().size();
            size += outputs;
            if (size > MAX_WEIGHT || !model.budget.tryCacheScan(1)) return null;
        }
        Set<K> goals = new HashSet<>();
        for (var goal : model.goals.entrySet()) if (goal.getValue().signum() != 0) goals.add(goal.getKey());
        var value = new Template<>(model, complete, kept, bodies, Set.copyOf(goals), size);
        model.budget.checkpoint();
        return value;
    }
}
