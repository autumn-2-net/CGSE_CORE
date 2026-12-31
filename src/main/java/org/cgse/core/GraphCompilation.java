// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CompletableFuture;
import java.util.function.Predicate;

/**
 * One selected graph. A cached graph is reusable exactly when discovery
 * would make the same decisions. Keep the cut reached by the traversal,
 * never an entire network's unrelated emittable set.
 */
public final class GraphCompilation<K> implements PlanningScheduler.Cursor<GraphCompiler.Compiled<K>>, AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final GraphCompiler.CacheKey<K> key;
    private final Set<K> external;
    private final int supplied;
    private final boolean forceCraft;
    private final PlanningBudget budget;
    private GraphCompiler.CachedGraph<K> candidate;
    private Iterator<K> check;
    private enum Check { LEAVES, SELECTED, EXTERNAL }
    private Check checking;
    private List<K> cut;
    private final Predicate<K> stockLeaf;
    private final Set<String> active;
    private final Credit<K> credit;
    private Lookup<K> lookup;
    private boolean lookedUp;
    private volatile boolean closed;
    private volatile GraphTraversal<K> building;
    private GraphCompiler.Compiled<K> result;

    /** The planner has already frozen external. Snapshot public selections before any callbacks. */
    GraphCompilation(GraphCompiler<K> compiler, K target, Set<K> additional, Map<K, Integer> choices,
                     Set<String> excluded, Set<K> external, boolean forceCraft, PlanningBudget budget) {
        this(compiler, target, additional, choices, excluded, external, forceCraft, null, null, null, budget);
    }

    /** The stock-view owner freezes its predicate until discovery finishes.
     * No stock assumption can populate the inventory-independent cache. */
    GraphCompilation(GraphCompiler<K> compiler, K target, Set<K> additional, Map<K, Integer> choices,
                     Set<String> excluded, Predicate<K> stockLeaf, PlanningBudget budget) {
        this(compiler, target, additional, choices, excluded, Set.of(), false,
                Objects.requireNonNull(stockLeaf), null, null, budget);
    }

    /** A fixed word may have bindings outside its active support. Never
     * publish the restricted projection as a complete source choice. */
    static <K> GraphCompilation<K> forWitness(GraphCompiler<K> compiler, K target, Set<String> active,
                                               PlanningBudget budget) {
        return new GraphCompilation<>(compiler, target, Set.of(), Map.of(), Set.of(),
                Set.of(), false, k -> false, active, null, budget);
    }

    /**
     * Project one supply row for a positive witness. Only the active order
     * knows the preferred bindings. Neither this view nor its SCC partition
     * can stand for a traversal of the original catalog.
     */
    record Credit<K>(Map<K, GraphRecipe<K>> selected, K target, GraphRecipe<K> alternative,
                     GraphRecipe<K> original, GraphRecipe<K> reduced) {
        GraphRecipe<K> producer(K key, GraphRecipe<K> source) {
            if (source != original) return source;
            return reduced.executionOutputs().containsKey(key) ? reduced : null;
        }

        GraphRecipe<K> preferred(K key) {
            return producer(key, alternative != null && target.equals(key) ? alternative : selected.get(key));
        }
    }

    static <K> GraphCompilation<K> forCredit(GraphCompiler<K> compiler, Credit<K> credit, Set<K> additional,
                                              Set<String> excluded, PlanningBudget budget) {
        return new GraphCompilation<>(compiler, credit.target(), additional, Map.of(), excluded,
                Set.of(), false, k -> false, null, credit, budget);
    }

    private GraphCompilation(GraphCompiler<K> compiler, K target, Set<K> additional, Map<K, Integer> choices,
                            Set<String> excluded, Set<K> external, boolean forceCraft,
                            Predicate<K> stockLeaf, Set<String> active, Credit<K> credit, PlanningBudget budget) {
        this.credit = credit;
        this.stockLeaf = stockLeaf;
        this.active = active;
        this.compiler = compiler;
        this.external = external;
        this.forceCraft = forceCraft;
        this.budget = budget;
        supplied = external.size() - (forceCraft && external.contains(target) ? 1 : 0);
        key = new GraphCompiler.CacheKey<>(target, List.copyOf(additional), GraphSourceChoices.freeze(choices),
                Set.copyOf(excluded), supplied != 0);
    }

    /** A hash narrows the candidates only. Every component is compared
     * exactly outside the compiler monitor, including ordered extra roots.
     * Keep the observed bucket for replacement after a real traversal. */
    static final class Lookup<K> {
        final GraphCompiler.CacheKey<K> key;
        int hash;
        List<GraphCompiler.CachedGraph<K>> bucket;
        GraphCompiler.CachedGraph<K> entry;
        private int root, position, decisionHash, exclusionHash, remaining;
        private Iterator<Map.Entry<K, Integer>> decisions;
        private GraphSourceChoices.Comparison comparison;
        private Iterator<String> exclusions;
        private boolean started, foldRoots;

        Lookup(GraphCompiler.CacheKey<K> key) { this.key = key; }

        // The public cache inspection and publication APIs are synchronous
        // and have no order budget. They use exactly the same comparisons.
        boolean advance(GraphCompiler<K> compiler, PlanningBudget budget) {
            do {
                int limit = budget == null ? Integer.MAX_VALUE : budget.cacheScanBatch(16);
                remaining = limit;
                try {
                    while (takeScan()) {
                        if (visit(compiler)) {
                            if (budget != null) budget.checkCancellation();
                            return true;
                        }
                    }
                } finally {
                    if (budget != null) budget.recordCacheScans(limit - remaining);
                }
            } while (budget == null || budget.continueTurn());
            return false;
        }

        private boolean takeScan() {
            if (remaining == 0) return false;
            remaining--;
            return true;
        }

        private boolean visit(GraphCompiler<K> compiler) {
            if (bucket == null) {
                if (!digest()) return false;
                if (foldRoots) return true;
                bucket = compiler.selections(hash);
                if (bucket == null) return true;
                if (!key.additional().isEmpty() || !key.choices().isEmpty() || !key.excluded().isEmpty())
                    return false;
            }
            var peer = bucket.get(position);
            if (!matches(peer.key)) {
                started = false;
                comparison = null;
                exclusions = null;
                if (++position == bucket.size()) return true;
            } else if (root == key.additional().size() &&
                    (comparison == null || !comparison.hasNext()) && exclusions == null) {
                entry = peer;
                compiler.touch(peer);
                return true;
            }
            return false;
        }

        private boolean digest() {
            if (!started) {
                started = true;
                hash = Objects.hashCode(key.target());
                if (key.choices() instanceof GraphSourceChoices<?> shared) decisionHash = shared.hashCode();
                else if (!key.choices().isEmpty()) decisions = key.choices().entrySet().iterator();
                if (!key.excluded().isEmpty()) exclusions = key.excluded().iterator();
            } else if (!foldRoots && root < key.additional().size()) {
                do {
                    hash = 31 * hash + key.additional().get(root++).hashCode();
                } while (root < key.additional().size() && takeScan());
            } else if (decisions != null) {
                hashDecisions();
            } else {
                do {
                    exclusionHash += exclusions.next().hashCode();
                    if (!exclusions.hasNext()) exclusions = null;
                } while (exclusions != null && takeScan());
            }
            if ((!foldRoots && root < key.additional().size()) || decisions != null || exclusions != null) return false;
            if (!foldRoots) finishHash();
            started = false;
            return true;
        }

        private void finishHash() {
            hash = 31 * (31 * (31 * hash + decisionHash) + exclusionHash) + Boolean.hashCode(key.projected());
        }

        private void hashDecisions() {
            do {
                var decision = decisions.next();
                decisionHash += decision.getKey().hashCode() ^ decision.getValue().hashCode();
                if (!decisions.hasNext()) decisions = null;
            } while (decisions != null && takeScan());
        }

        private boolean matches(GraphCompiler.CacheKey<K> other) {
            if (!started) {
                if (key.projected() != other.projected() || key.additional().size() != other.additional().size() ||
                        key.choices().size() != other.choices().size() || key.excluded().size() != other.excluded().size() ||
                        !Objects.equals(key.target(), other.target())) return false;
                started = true;
                root = 0;
                if (!key.choices().isEmpty() && key.choices() != other.choices())
                    comparison = new GraphSourceChoices.Comparison(key.choices(), other.choices());
                if (!key.excluded().isEmpty() && key.excluded() != other.excluded())
                    exclusions = key.excluded().iterator();
                return true;
            }
            if (root < key.additional().size()) {
                do {
                    int index = root++;
                    if (!key.additional().get(index).equals(other.additional().get(index))) return false;
                } while (root < key.additional().size() && takeScan());
            } else if (comparison != null && comparison.hasNext()) {
                do {
                    if (!comparison.matchesNext()) return false;
                } while (comparison.hasNext() && takeScan());
            } else {
                do {
                    if (!other.excluded().contains(exclusions.next())) return false;
                    if (!exclusions.hasNext()) exclusions = null;
                } while (exclusions != null && takeScan());
            }
            return true;
        }
    }

    private void probe() {
        try {
            var cursor = lookup;
            if (cursor == null) {
                lookup = cursor = new Lookup<>(key);
                cursor.foldRoots = !key.additional().isEmpty() && !compiler.hasSelections();
            }
            if (!cursor.advance(compiler, budget)) return;
            lookedUp = true;
            candidate = cursor.entry;
            if (candidate == null || candidate.leaves == null || candidate.leaves.size() > supplied) matched(false);
            else if (supplied == 0) matched(true);
            else {
                check = candidate.leaves.iterator();
                checking = Check.LEAVES;
            }
        } catch (RuntimeException failure) {
            decline(failure);
        }
    }

    // With no possible hit, discover and admit each root before computing
    // its contribution. Never delay a completed graph to hash a cold key.
    private void foldRoot(K material) {
        var cursor = lookup;
        if (cursor == null) return;
        try {
            budget.cacheScan();
            cursor.hash = 31 * cursor.hash + material.hashCode();
            if (++cursor.root == key.additional().size()) cursor.finishHash();
        } catch (RuntimeException failure) {
            lookup = null;
            budget.failedPreparation("compiled_cache_write", failure);
        }
    }

    private boolean emitted(K material) {
        return (!forceCraft || !key.target().equals(material)) && external.contains(material);
    }

    private void decline(RuntimeException failure) {
        budget.failedLookup("compiled_cache_read", failure);
        lookup = null;
        lookedUp = true;
        matched(false);
    }

    private void matched(boolean hit) {
        if (hit) {
            result = candidate.graph;
            lookup = null;
        }
        compiler.checkedSelection(hit);
        candidate = null;
        check = null;
    }

    // All previously cut keys are still cut and no previously selected
    // producer is cut. By induction from the ordered roots the traversal
    // is unchanged. A key with no selectable producer cannot add any edges.
    // Check the shorter side of the second intersection outside the lock.
    private void compare() {
        do {
            if (!check.hasNext()) {
                if (checking != Check.LEAVES || candidate.leaves.size() == supplied) {
                    matched(true);
                    return;
                }
                var selected = candidate.graph.selected().keySet();
                checking = selected.size() <= external.size() ? Check.SELECTED : Check.EXTERNAL;
                check = (checking == Check.SELECTED ? selected : external).iterator();
                continue;
            }
            budget.cacheScan();
            K material = check.next();
            boolean conflict = switch (checking) {
                case LEAVES -> !emitted(material);
                case SELECTED -> emitted(material);
                case EXTERNAL -> (!forceCraft || !key.target().equals(material))
                        && candidate.graph.selected().containsKey(material);
            };
            if (conflict) {
                matched(false);
                return;
            }
        } while (budget.continueTurn());
    }

    private boolean leaf(K material) {
        if (supplied == 0 || !emitted(material)) return false;
        if (cut == null) cut = new ArrayList<>();
        cut.add(material);
        return true;
    }

    PlanningBudget ownerBudget() { return budget; }

    @Override public TaskTransition resume(PlanningScheduler.Slice slice) {
        if (slice != null && !slice.nextUncharged()) return TaskTransition.YIELDED;
        if (step(slice)) return TaskTransition.FINISHED;
        var waiting = pendingWave();
        return waiting == null ? TaskTransition.RUNNABLE : TaskTransition.waiting(PlanningWave.observe(waiting));
    }

    public boolean step() { return step(null); }

    /** Drive one operation of the same cursor on every public entry.
     * No cache lookup starts the active timeout while this work is queued. */
    boolean step(PlanningScheduler.Slice slice) {
        if (result != null) {
            budget.checkCancellation();
            return true;
        }
        if (closed) throw new IllegalStateException("Graph compilation retired");
        try (var costs = budget.trace(PlanningCostTrace.Stage.PREPARE)) {
            return advanceSelection(slice);
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private boolean advanceSelection(PlanningScheduler.Slice slice) {
        if (!lookedUp && stockLeaf == null) {
            probe();
            if (!lookedUp || result != null || budget.yieldRequested()) return result != null;
        }
        if (candidate != null) {
            try {
                compare();
            } catch (RuntimeException failure) {
                decline(failure);
            }
            return result != null;
        }
        var traversal = building;
        if (traversal == null) {
            traversal = new GraphTraversal<>(compiler, key, active, credit,
                    stockLeaf == null ? this::leaf : stockLeaf,
                    lookup != null && lookup.foldRoots ? this::foldRoot : null, budget);
            synchronized (this) {
                if (closed) throw new IllegalStateException("Graph compilation retired");
                building = traversal;
            }
        }
        if (!traversal.step(slice)) return false;
        var graph = traversal.result();
        var observed = lookup;
        if (observed != null) {
            try {
                budget.cacheScan();
                compiler.retain(observed, graph, cut == null ? List.of() : Collections.unmodifiableList(cut));
            } catch (RuntimeException failure) {
                PlanRetention.secondaryFailure(budget, "compiled_cache_write", failure);
            }
        }
        lookup = null;
        result = graph;
        building = null;
        return true;
    }

    PlanningWave pendingWave() {
        var current = building;
        return current == null ? null : current.pendingWave();
    }

    @Override public CompletableFuture<?> waitingFor() { return PlanningWave.observe(pendingWave()); }

    @Override public GraphCompiler.Compiled<K> result() {
        if (result == null) throw new IllegalStateException("Graph is still being built");
        return result;
    }

    @Override public synchronized void close() {
        if (closed) return;
        closed = true;
        lookup = null;
        if (building != null) {
            building.close();
            // An abandoned cursor can outlive the job. Keep its barrier
            // observable until worker-owned rows have drained.
            PlanningWave.releaseAfter(building.pendingWave(), () -> building = null);
        }
    }
}
