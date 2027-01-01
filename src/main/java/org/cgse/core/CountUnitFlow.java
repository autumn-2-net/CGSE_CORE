// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Recognizes unit-token conversion networks whose cycles cannot discharge forced production. */
final class CountUnitFlow<K> implements AutoCloseable {
    private final RecipeCountModel<K> model;
    private final PlanningBudget budget;
    private final K target;
    private final Map<K, Long> units = new HashMap<>(), catalysts = new HashMap<>();
    private long bytes;
    private int column;
    private K source, destination;
    private Iterator<Map.Entry<K, Long>> ports, tools;
    private Iterator<K> products;
    private boolean outputs, done, required;

    static <K> boolean requiresNetProduction(RecipeCountModel<K> model, K target) {
        try (var flow = new CountUnitFlow<>(model, target)) {
            while (!flow.step()) { /* Direct certificate check. */ }
            return flow.required();
        }
    }

    CountUnitFlow(RecipeCountModel<K> model, K target) {
        this.model = model;
        this.target = target;
        budget = model.budget;
        long size = 1024L + 256L * model.keys.size();
        if (budget.tryReserve(size)) bytes = size;
        else done = true;
    }

    boolean step() {
        if (done) return true;
        do {
            if (column < model.recipes.size()) {
                if (!advanceRecipe()) return done = true;
            } else if (products == null) {
                if (!Long.valueOf(1).equals(units.get(target))) return done = true;
                products = units.keySet().iterator();
                tools = catalysts.entrySet().iterator();
            } else if (products.hasNext()) {
                budget.charge(1);
                // A mandatory second product can make exporting existing
                // target stock necessary. This certificate has one flow goal.
                K key = products.next();
                if (!key.equals(target) && model.goal(key).signum() > 0) return done = true;
            } else if (tools.hasNext()) {
                budget.charge(1);
                // Read arcs must be immutable, already funded tools. A token
                // moved by another edge could enable a necessary startup cycle.
                var catalyst = tools.next();
                if (units.containsKey(catalyst.getKey()) || !model.external.contains(catalyst.getKey()) &&
                        model.stock.getOrDefault(catalyst.getKey(), 0L) < catalyst.getValue()) return done = true;
            } else {
                budget.note("count_unit_flow", "unit_conversion_certificate; materials=" + units.size() +
                        "; recipes=" + model.recipes.size() + "; target_quantum=1; all_model_sources");
                required = true;
                return done = true;
            }
        } while (!budget.yieldRequested());
        return false;
    }

    private boolean advanceRecipe() {
        var recipe = model.recipes.get(column);
        if (ports == null) {
            budget.charge(1);
            if (recipe.batchSensitiveInputs()) return false;
            ports = recipe.inputs().entrySet().iterator();
            return true;
        }
        if (!ports.hasNext() && !outputs) {
            outputs = true;
            ports = recipe.outputs().entrySet().iterator();
        }
        if (!ports.hasNext()) {
            // Every productive edge moves exactly one token. Free producers,
            // sinks, joint inputs and coproducts need general solving.
            if ((source == null) != (destination == null)) return false;
            column++;
            ports = null;
            outputs = false;
            source = destination = null;
            return true;
        }
        budget.charge(1);
        var port = ports.next();
        K key = port.getKey();
        if (outputs) {
            if (recipe.inputs().containsKey(key)) return true;
            if (destination != null) return false;
            destination = key;
        } else {
            long returned = recipe.outputs().getOrDefault(key, 0L);
            if (returned == port.getValue()) {
                catalysts.merge(key, port.getValue(), Math::max);
                return true;
            }
            if (returned != 0 || source != null) return false;
            source = key;
        }
        Long old = units.putIfAbsent(key, port.getValue());
        return old == null || old.equals(port.getValue());
    }

    boolean required() {
        if (!done) throw new IllegalStateException("Incomplete unit flow");
        return required;
    }

    @Override public void close() {
        budget.release(bytes);
        bytes = 0;
        done = true;
    }
}
