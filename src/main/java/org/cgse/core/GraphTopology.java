// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Ordered selection. The fingerprint selects a donor, never a proof of equality. */
final class GraphTopology<K> {
    record Key(int count, int fingerprint) {}

    final List<GraphRecipe<K>> recipes;
    final Key key;

    /** Discovery transfers its finished list. Material hubs are not recipe rows. */
    GraphTopology(List<GraphRecipe<K>> ordered, int fingerprint) {
        recipes = Collections.unmodifiableList(ordered);
        key = new Key(ordered.size(), fingerprint);
    }

    /**
     * The cache lock is released before comparing the first recipe. A failed
     * port comparison is optional index work. It must not make cold compilation
     * impossible. Once matching is complete, materializing the new partition
     * is ordinary compilation. Selections and stock are never borrowed.
     */
    static final class Rebinding<K> implements AutoCloseable {
        private final GraphTopology<K> current;
        private final GraphCompiler.TopologyDonor<K> donor;
        private final PlanningBudget budget;
        private Map<GraphRecipe<K>, GraphRecipe<K>> replacements;
        private Iterator<K> left, right;
        private GraphRecipe<K> before, after;
        private List<GraphCompiler.Region<K>> rebound, result;
        private List<GraphRecipe<K>> members;
        private int recipe, region, member;
        private boolean physical, changed;
        private long memory;

        Rebinding(GraphTopology<K> current, GraphCompiler.TopologyDonor<K> donor, PlanningBudget budget) {
            this.current = current;
            this.donor = donor;
            this.budget = budget;
        }

        boolean step() {
            if (recipe < current.recipes.size()) {
                budget.cacheScan();
                if (left == null) {
                    before = donor.topology().recipes.get(recipe);
                    after = current.recipes.get(recipe);
                    if (before == after) {
                        recipe++;
                        return false;
                    }
                    if (before.inputs().size() != after.inputs().size() ||
                            before.executionOutputs().size() != after.executionOutputs().size()) return true;
                    left = before.inputs().keySet().iterator();
                    right = after.inputs().keySet().iterator();
                    physical = false;
                } else if (left.hasNext()) {
                    K a = left.next(), b = right.next();
                    // Physical keys also determine hub encounter order in
                    // collision tree bins. Input keys perform lookups only.
                    if (physical || a == b) return a != b;
                    try {
                        return !a.equals(b);
                    } catch (RuntimeException fault) {
                        // The donor can outlive its host keys. A stale key
                        // invalidates the hint only. A real stop propagates.
                        PlanRetention.checkSignal(fault);
                        var stop = PlanRetention.exhaustion(fault);
                        if (stop != null) throw stop;
                        budget.note("graph_topology", "discarded stale donor");
                        return true;
                    }
                } else if (!physical) {
                    left = before.executionOutputs().keySet().iterator();
                    right = after.executionOutputs().keySet().iterator();
                    physical = true;
                } else {
                    if (replacements == null) {
                        // The old partition contains no more than one region
                        // and one replacement entry per selected recipe.
                        long bytes = 256L + 128L * current.recipes.size();
                        if (!budget.tryReserveSpare(bytes)) return true;
                        memory = bytes;
                        replacements = new IdentityHashMap<>();
                    }
                    replacements.put(before, after);
                    left = right = null;
                    recipe++;
                }
                return false;
            }
            if (replacements == null) {
                result = donor.regions();
                return true;
            }
            if (rebound == null) rebound = new ArrayList<>(donor.regions().size());
            if (region == donor.regions().size()) {
                result = Collections.unmodifiableList(rebound);
                return true;
            }
            budget.compilationScan();
            var source = donor.regions().get(region);
            var rows = source.recipes();
            if (member < rows.size()) {
                var old = rows.get(member++);
                var replacement = replacements.get(old);
                if (rows.size() == 1) {
                    rebound.add(replacement == null ? source :
                            new GraphCompiler.Region<>(List.of(replacement), source.cyclic()));
                    member = 0;
                    region++;
                    return false;
                }
                if (members == null) members = new ArrayList<>(rows.size());
                changed |= replacement != null;
                members.add(replacement == null ? old : replacement);
                return false;
            }
            rebound.add(changed ? new GraphCompiler.Region<>(members, source.cyclic()) : source);
            changed = false;
            members = null;
            member = 0;
            region++;
            return false;
        }

        boolean exact() { return result != null && replacements == null; }
        List<GraphCompiler.Region<K>> result() { return result; }

        @Override public void close() {
            budget.release(memory);
            memory = 0;
        }
    }
}
