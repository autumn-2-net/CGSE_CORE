// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/**
 * One selected graph. A cached graph is reusable exactly when discovery
 * would make the same decisions. Keep the cut reached by the traversal,
 * never an entire network's unrelated emittable set.
 */
final class GraphSelection<K> implements AutoCloseable {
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
    private GraphCompilation<K> building;
    private GraphCompiler.Compiled<K> result;

    /** The planner has already frozen external. Snapshot public selections before any callbacks. */
    GraphSelection(GraphCompiler<K> compiler, K target, Set<K> additional, Map<K, Integer> choices,
                   Set<String> excluded, Set<K> external, boolean forceCraft, PlanningBudget budget) {
        this.compiler = compiler;
        this.external = external;
        this.forceCraft = forceCraft;
        this.budget = budget;
        supplied = external.size() - (forceCraft && external.contains(target) ? 1 : 0);
        key = new GraphCompiler.CacheKey<>(target, List.copyOf(additional), GraphSourceChoices.freeze(choices),
                Set.copyOf(excluded), supplied != 0);
        try {
            visitKey();
            candidate = compiler.candidate(key);
            if (candidate == null || candidate.leaves().size() > supplied) matched(false);
            else if (supplied == 0) matched(true);
            else {
                check = candidate.leaves().iterator();
                checking = Check.LEAVES;
            }
        } catch (RuntimeException failure) {
            decline(failure);
        }
    }

    private void visitKey() {
        budget.cacheScan();
        if (!key.additional().isEmpty()) budget.cacheScans(key.additional().size());
        if (!key.choices().isEmpty() && !(key.choices() instanceof GraphSourceChoices<?>))
            budget.cacheScans(key.choices().size());
        if (!key.excluded().isEmpty()) budget.cacheScans(key.excluded().size());
    }

    private boolean emitted(K material) {
        return (!forceCraft || !key.target().equals(material)) && external.contains(material);
    }

    private void decline(RuntimeException failure) {
        budget.failedLookup("compiled_cache_read", failure);
        matched(false);
    }

    private void matched(boolean hit) {
        if (hit) result = candidate.graph();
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
                if (checking != Check.LEAVES || candidate.leaves().size() == supplied) {
                    matched(true);
                    return;
                }
                var selected = candidate.graph().selected().keySet();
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
                        && candidate.graph().selected().containsKey(material);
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

    boolean step(PlanningScheduler.Slice slice) {
        if (result != null) return true;
        if (candidate != null) {
            try {
                compare();
            } catch (RuntimeException failure) {
                decline(failure);
            }
            return result != null;
        }
        if (building == null)
            building = new GraphCompilation<>(compiler, key.target(), key.additional(), key.choices(),
                    key.excluded(), this::leaf, budget);
        if (!building.step(slice)) return false;
        result = building.result();
        try {
            visitKey();
            compiler.retain(key, result, cut == null ? List.of() : Collections.unmodifiableList(cut));
        } catch (RuntimeException failure) {
            PlanRetention.secondaryFailure(budget, "compiled_cache_write", failure);
        }
        return true;
    }

    PlanningWave pendingWave() { return building == null ? null : building.pendingWave(); }
    GraphCompiler.Compiled<K> result() { return Objects.requireNonNull(result); }
    @Override public void close() { if (building != null) building.close(); }
}
