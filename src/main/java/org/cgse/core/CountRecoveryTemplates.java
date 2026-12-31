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

        private Template(RecipeCountModel<K> model, List<GraphRecipe<K>> sources, List<GraphRecipe<K>> recipes,
                         List<GraphRecipe<K>> retained, Map<String, PlanStep> bodies,
                         Set<K> goals, Set<K> external, long weight) {
            this.sources = sources;
            this.recipes = recipes;
            this.retained = retained;
            this.bodies = Collections.unmodifiableMap(bodies);
            this.goals = Collections.unmodifiableSet(goals);
            this.external = Collections.unmodifiableSet(external);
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
                candidate = null;
                slot = snapshot.size();
                model.budget.failedLookup("count_recovery_cache", failure);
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

    Preparation prepare(RecipeCountModel<K> model, Collection<GraphRecipe<K>> recipes,
                        Collection<GraphRecipe<K>> retained, Map<String, PlanStep> bodies) {
        return new Preparation(model, recipes, retained, bodies);
    }

    Template<K> remember(RecipeCountModel<K> model, Collection<GraphRecipe<K>> recipes,
                         Collection<GraphRecipe<K>> retained, Map<String, PlanStep> bodies) {
        try (var writing = prepare(model, recipes, retained, bodies)) {
            while (!writing.step()) {}
            return writing.result();
        }
    }

    /** Visit each row once, taking a snapshot only when the caller did not transfer ownership. */
    private static final class Rows<K> {
        final Iterator<GraphRecipe<K>> cursor;
        final List<GraphRecipe<K>> rows;
        final boolean borrowed;

        Rows(Collection<GraphRecipe<K>> values) {
            borrowed = values instanceof FrozenRecipes<?> || values instanceof GraphRecipeCatalog<?>;
            rows = borrowed ? FrozenRecipes.freeze(values) : new ArrayList<>(values.size());
            cursor = values.iterator();
        }

        GraphRecipe<K> next() {
            var row = Objects.requireNonNull(cursor.next());
            if (!borrowed) rows.add(row);
            return row;
        }

        List<GraphRecipe<K>> freeze() { return borrowed ? rows : FrozenRecipes.owned(rows); }
    }

    /** Only completed programs enter here. Discovery and indexing are current-order work. */
    final class Preparation implements AutoCloseable {
        private final RecipeCountModel<K> model;
        private final Collection<GraphRecipe<K>> recipes, retained;
        private final Map<String, PlanStep> bodies;
        private final GraphMode mode;
        private final List<GraphRecipe<K>> verification;
        private Rows<K> sources, complete, kept;
        private Iterator<Map.Entry<K, BigInteger>> goals;
        private Iterator<K> external;
        private Iterator<Map.Entry<String, PlanStep>> programs;
        private Set<K> positive, supply;
        private Map<String, PlanStep> saved;
        private long size, retainedOutputs;
        private int index;
        private boolean active, done, identical;
        private Template<K> result;

        private Preparation(RecipeCountModel<K> model, Collection<GraphRecipe<K>> recipes,
                            Collection<GraphRecipe<K>> retained, Map<String, PlanStep> bodies) {
            this.model = model;
            this.recipes = recipes;
            this.retained = retained;
            this.bodies = bodies;
            mode = model.graphMode;
            verification = model.verificationRecipes;
        }

        boolean step() {
            if (done) return true;
            try {
                do {
                    if (!active) {
                        if (!open()) return finish(null);
                    } else if (sources != null && sources.cursor.hasNext()) {
                        if (!model.budget.tryCacheScan(1)) return finish(null);
                        sources.next();
                    } else if (complete.cursor.hasNext()) {
                        if (!model.budget.tryCacheScan(1)) return finish(null);
                        var row = complete.next();
                        size += row.inputs().size() + (long) row.outputs().size();
                        if (size > MAX_WEIGHT) return finish(null);
                    } else if (kept != null && kept.cursor.hasNext()) {
                        if (!model.budget.tryCacheScan(1)) return finish(null);
                        var row = kept.next();
                        // Sharing a compiler requires the same ordered bindings, not record equality.
                        if (identical && complete.rows.get(index++) != row) identical = false;
                        retainedOutputs += row.executionOutputs().size();
                        if (!identical && size + retainedOutputs > MAX_WEIGHT) return finish(null);
                    } else if (goals.hasNext()) {
                        if (!model.budget.tryCacheScan(1)) return finish(null);
                        var goal = goals.next();
                        if (goal.getValue().signum() != 0) positive.add(Objects.requireNonNull(goal.getKey()));
                    } else if (external.hasNext()) {
                        if (!model.budget.tryCacheScan(1)) return finish(null);
                        supply.add(Objects.requireNonNull(external.next()));
                    } else if (programs.hasNext()) {
                        if (!model.budget.tryCacheScan(1)) return finish(null);
                        var body = programs.next();
                        saved.put(body.getKey(), body.getValue());
                    } else {
                        model.budget.checkpoint();
                        if (mode != model.graphMode || verification != model.verificationRecipes) return finish(null);
                        var all = complete.freeze();
                        return finish(new Template<>(model, sources == null ? model.recipes : sources.freeze(),
                                all, identical ? all : kept.freeze(), saved, positive, supply,
                                identical ? size : size + retainedOutputs));
                    }
                } while (model.budget.continueTurn());
                return false;
            } catch (RuntimeException failure) {
                close();
                model.budget.failedPreparation("count_recovery_cache", failure);
                return true;
            } catch (Error failure) {
                close();
                throw failure;
            }
        }

        private boolean open() {
            synchronized (CountRecoveryTemplates.this) {
                if (!reusable || preparing) return false;
                preparing = active = true;
            }
            // One bounded independent workspace per catalog. Capacity includes
            // aliases and body payloads, but only actual visits consume service.
            size = (long) model.recipes.size() + recipes.size() + retained.size() + 4L * bodies.size()
                    + model.goals.size() + model.external.size();
            if (recipes.isEmpty() || size > MAX_WEIGHT) return false;
            boolean shared = model.closure != null && model.recipes == model.closure.recipes();
            long scans = 1L + (shared ? 0 : model.recipes.size()) + recipes.size()
                    + (retained == recipes ? 0 : retained.size()) + model.goals.size() + model.external.size() + bodies.size();
            if (scans > model.budget.remainingCachePreparationTicks() / PlanningBudget.Operation.SCAN.ticks) {
                model.budget.checkpoint();
                return false;
            }
            if (!model.budget.tryCacheScan(1)) return false;
            // Closure compilation relinquishes the immutable ordered list before model admission.
            if (!shared) sources = new Rows<>(model.recipes);
            complete = new Rows<>(recipes);
            if (retained != recipes) kept = new Rows<>(retained);
            identical = retained.size() == recipes.size();
            goals = model.goals.entrySet().iterator();
            external = model.external.iterator();
            programs = bodies.entrySet().iterator();
            positive = new HashSet<>(1 + model.goals.size() * 4 / 3);
            supply = new HashSet<>(1 + model.external.size() * 4 / 3);
            saved = new LinkedHashMap<>(1 + bodies.size() * 4 / 3);
            return true;
        }

        private boolean finish(Template<K> value) {
            sources = complete = kept = null;
            goals = null;
            external = null;
            programs = null;
            positive = supply = null;
            saved = null;
            if (active) synchronized (CountRecoveryTemplates.this) {
                if (value != null) {
                    templates.add(0, value);
                    weight += value.weight;
                    // Each entry can also own two child compiler caches.
                    while (templates.size() > 8 || weight > MAX_WEIGHT) {
                        weight -= templates.remove(templates.size() - 1).weight;
                        evictions++;
                    }
                }
                preparing = active = false;
            }
            result = value;
            return done = true;
        }

        Template<K> result() {
            if (!done) throw new IllegalStateException("Incomplete template preparation");
            return result;
        }

        @Override public void close() {
            if (!done) finish(null);
        }
    }
}
