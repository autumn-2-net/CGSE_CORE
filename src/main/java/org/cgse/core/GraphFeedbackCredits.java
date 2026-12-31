// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A resumable scan of the selected SCCs, independent of the size of the
 * supplier catalog. Retain only feedback credits, in deterministic order. */
final class GraphFeedbackCredits<K> implements AutoCloseable {
    record Credit<K>(GraphRecipe<K> recipe, K material) {}

    private final Iterator<GraphCompiler.Region<K>> regions;
    private final K target;
    private final PlanningBudget budget;
    private final List<Credit<K>> direct = new ArrayList<>(), upstream = new ArrayList<>();
    private List<GraphRecipe<K>> component;
    private int cursor;
    private Set<K> consumed;
    private Iterator<K> inputs, outputs;
    private GraphRecipe<K> source;
    private long scratch, retained;
    private boolean listingOutputs;

    GraphFeedbackCredits(GraphCompiler.Compiled<K> graph, K target, PlanningBudget budget) {
        this.regions = graph.regions().iterator();
        this.target = target;
        this.budget = budget;
    }

    int size() { return direct.size() + upstream.size(); }

    Credit<K> get(int index) {
        return index < direct.size() ? direct.get(index) : upstream.get(index - direct.size());
    }

    boolean step() {
        do {
            if (component == null && !regions.hasNext()) return true;
            budget.compilationScan();
            if (component == null) {
                var region = regions.next();
                if (region.cyclic()) component = region.recipes();
            } else if (inputs != null) {
                K key = inputs.next();
                if (!consumed.contains(key)) {
                    budget.reserve(64);
                    scratch += 64;
                    consumed.add(key);
                }
                if (!inputs.hasNext()) inputs = null;
            } else if (outputs != null) {
                K key = outputs.next();
                if (!target.equals(key) && !source.reusableInputs().containsKey(key) && consumed.contains(key)) {
                    budget.reserve(48);
                    retained += 48;
                    (source.outputs().containsKey(target) ? direct : upstream).add(new Credit<>(source, key));
                }
                if (!outputs.hasNext()) outputs = null;
            } else if (cursor < component.size()) {
                source = component.get(cursor++);
                if (consumed == null) {
                    if (source.executionOutputs().size() > 1) {
                        consumed = new HashSet<>();
                        cursor = 0;
                    }
                } else if (!listingOutputs) {
                    if (!source.inputs().isEmpty()) inputs = source.inputs().keySet().iterator();
                } else if (source.executionOutputs().size() > 1) {
                    outputs = source.executionOutputs().keySet().iterator();
                }
            } else if (consumed != null && !listingOutputs) {
                listingOutputs = true;
                cursor = 0;
            } else {
                releaseComponent();
            }
        } while (budget.continueTurn());
        return false;
    }

    private void releaseComponent() {
        budget.release(scratch);
        scratch = 0;
        cursor = 0;
        consumed = null;
        inputs = outputs = null;
        component = null;
        source = null;
        listingOutputs = false;
    }

    @Override public void close() {
        releaseComponent();
        direct.clear();
        upstream.clear();
        budget.release(retained);
        retained = 0;
    }
}
