// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/**
 * Immutable producer counts and activation dependencies for a conservation
 * query. These are logical flows: a reusable return is an output and a
 * configuration-only read is not a debit. A physical source index alone
 * cannot establish these facts. Keep the target-first elimination order.
 */
final class ConservationPorts<K> {
    private final List<GraphRecipe<K>> domain;
    private final Map<K, Integer> ids = new HashMap<>();
    private final List<K> keys = new ArrayList<>();
    private final IntRow producerCounts = new IntRow();
    private final List<IntRow> consumers = new ArrayList<>();
    private final int[] inputs;
    private long ports, bytes;
    private int produced;

    private ConservationPorts(List<GraphRecipe<K>> domain) {
        this.domain = domain;
        inputs = new int[domain.size()];
    }

    boolean matches(List<GraphRecipe<K>> recipes, K target) {
        return recipes == domain && target.equals(keys.get(0));
    }

    long portCount() { return ports; }

    // Builder.step visits every row and every input/output exactly once.
    long buildWork() { return domain.size() + ports; }
    long bytes() { return bytes; }
    List<K> keys() { return Collections.unmodifiableList(keys); }
    Map<K, Integer> ids() { return Collections.unmodifiableMap(ids); }
    int terminals() { return keys.size() - produced; }
    int producers(int key) { return producerCounts.get(key); }
    int dependencies(int recipe) { return inputs[recipe]; }
    IntRow consumers(int key) { return consumers.get(key); }

    static final class Builder<K> implements AutoCloseable {
        private final PlanningBudget budget;
        private final K target;
        private final List<GraphRecipe<K>> recipes;
        private ConservationPorts<K> result;
        private int current;
        private GraphRecipe<K> row;
        private Iterator<K> outputs;
        private Iterator<Map.Entry<K, Long>> inputs;
        private long memory;

        Builder(List<GraphRecipe<K>> recipes, K target, PlanningBudget budget) {
            this.target = target;
            this.recipes = recipes;
            this.budget = budget;
        }

        private void reserve(long bytes) {
            budget.reserve(bytes);
            memory += bytes;
        }

        private int key(K key) {
            var old = result.ids.get(key);
            if (old != null) return old;
            reserve(128);
            int id = result.keys.size();
            result.keys.add(key);
            result.ids.put(key, id);
            result.producerCounts.add(0);
            result.consumers.add(null);
            return id;
        }

        boolean step() {
            if (result == null) {
                reserve(256L + 4L * recipes.size());
                result = new ConservationPorts<>(recipes);
                key(target);
            }
            if (current == recipes.size()) return true;
            do {
                budget.charge(1);
                if (row == null) {
                    row = recipes.get(current);
                    outputs = row.outputs().keySet().iterator();
                    inputs = row.inputs().entrySet().iterator();
                    result.ports += row.outputs().size() + (long) row.inputs().size();
                } else if (outputs.hasNext()) {
                    int column = key(outputs.next());
                    if (result.producers(column) == 0) result.produced++;
                    result.producerCounts.increment(column);
                } else {
                    var in = inputs.next();
                    int id = key(in.getKey());
                    if (in.getValue().longValue() != row.configurationInputs().getOrDefault(in.getKey(), 0L)) {
                        IntRow use = result.consumers.get(id);
                        reserve(use == null ? 72 : 8);
                        if (use == null) result.consumers.set(id, use = new IntRow());
                        use.add(current);
                        result.inputs[current]++;
                    }
                }
                if (!outputs.hasNext() && !inputs.hasNext()) {
                    row = null;
                    if (++current == recipes.size()) return true;
                }
            } while (budget.continueTurn());
            return false;
        }

        ConservationPorts<K> take() {
            if (current != recipes.size() || result == null) throw new IllegalStateException("incomplete inputs");
            result.bytes = memory;
            memory = 0;
            var index = result;
            result = null;
            return index;
        }

        @Override public void close() {
            budget.release(memory);
            memory = 0;
            result = null;
        }
    }
}
