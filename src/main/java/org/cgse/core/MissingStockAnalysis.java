// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Monotone over-approximation of every allowed producer, including alternatives.
 * Inputs are never consumed. A recipe needs one full input batch, then every
 * resource it can increase is allowed to grow without bound. Finite components
 * keep their initial stock, giving an inductive optimistic inventory box.
 * Failure even in this relaxed model proves a missing starting resource; success
 * says nothing about quantities, ordering or seed recovery.
 */
final class MissingStockAnalysis<K> implements AutoCloseable {

    private final GraphCompiler<K> compiler;
    private GraphConsumers<K> sharedIndex;
    private GraphCatalogIndex.Builder<K> building;
    private final Map<K, Long> stock;
    private final Set<K> external, required;
    private final Set<String> excluded;
    private final K target;
    private final boolean force;
    private final PlanningBudget budget;
    private final List<GraphRecipe<K>> recipes;
    private int[] waiting;
    private int indexing, inaccessible;
    private Iterator<Map.Entry<K, Long>> inputs;
    private Iterator<K> checking;
    private final Map<K, List<Integer>> consumers = new HashMap<>();
    private final Set<K> produced = new HashSet<>();
    private final Set<K> unbounded = new HashSet<>();
    private final ArrayDeque<Integer> ready = new ArrayDeque<>();
    private Iterator<K> outputs;
    private GraphRecipe<K> firing;
    private Iterator<Integer> waking;
    private int[] indexedWaking;
    private int wakeCursor;
    private long memory;
    private boolean complete, blocked, closed;
    private FirstProduction<K> prefix;

    MissingStockAnalysis(GraphCompiler<K> compiler, K target, Map<K, Long> stock, Set<K> external,
                         Set<K> required, Set<String> excluded, boolean force, PlanningBudget budget) {
        this.compiler = compiler;
        recipes = compiler.catalog();
        this.target = target;
        this.stock = stock;
        this.external = external;
        this.required = required;
        this.excluded = excluded;
        this.force = force;
        this.budget = budget;
    }

    /** Local first-firing exclusions in exactly the count model's row order.
     * A projection may omit suppliers, so it cannot issue a target verdict. */
    MissingStockAnalysis(CountScheduleInput<K> domain) {
        compiler = null;
        recipes = domain.recipes;
        stock = domain.stock;
        external = domain.external;
        budget = domain.budget;
        target = null;
        excluded = Set.of();
        required = Set.of();
        force = false;
    }

    boolean step() { return step(true); }

    // A count repair asks only for unreachable rows, not a target verdict.
    boolean stepReachability() { return step(false); }

    private boolean step(boolean verifyTarget) {
        if (complete) return true;
        if (closed) throw new IllegalStateException("Missing stock analysis is closed");
        if (building != null) return finish();
        if (inputs != null) return readInputs();
        if (checking != null) return checkRequirements(verifyTarget);
        if (indexedWaking != null && wakeCursor < indexedWaking.length) {
            // The shared adjacency is a superset of the private waiting
            // list. Matching an edge that this request has already funded
            // is cache traversal. Only a real notification propagates stock.
            budget.cacheScan();
            int id = indexedWaking[wakeCursor++];
            if (waiting[id] > 0 && stock.getOrDefault(wakingKey, 0L) < recipes.get(id).inputs().get(wakingKey))
                wake(id);
            return false;
        }
        indexedWaking = null;
        if (waking != null && waking.hasNext()) {
            wake(waking.next());
            return false;
        }
        waking = null;
        budget.operation(PlanningBudget.Operation.SCAN, 1);
        if (prefix != null) {
            if (!prefix.step()) return false;
            blocked = prefix.blocked();
            prefix.close();
            prefix = null;
            return finish();
        }
        if (waiting == null) {
            if (compiler != null) sharedIndex = compiler.consumers(budget);
            reserve(16L + 4L * recipes.size());
            waiting = new int[recipes.size()];
        }
        if (indexing < recipes.size()) {
            int id = indexing++;
            GraphRecipe<K> recipe = recipes.get(id);
            if (excluded.contains(recipe.id())) {
                waiting[id] = -1;
                return false;
            }
            reserve(64);
            inputs = recipe.inputs().entrySet().iterator();
            return readInputs();
        }
        if (outputs != null && outputs.hasNext()) {
            K key = outputs.next();
            if (firing.executionOutputs().containsKey(key) && produced.add(key)) reserve(64);
            long consumed = firing.inputs().getOrDefault(key, 0L) - firing.configurationInputs().getOrDefault(key, 0L) + firing.reusableInputs().getOrDefault(key, 0L);
            if (firing.outputs().get(key) > consumed && unbounded.add(key)) {
                reserve(64);
                // Only previously deficient ports wait for this transition.
                // A finite initial stock may satisfy some, but not all, consumers.
                if (!external.contains(key)) {
                    wakingKey = key;
                    if (sharedIndex == null) waking = consumers.getOrDefault(key, List.of()).iterator();
                    else {
                        indexedWaking = sharedIndex.consumers(key);
                        wakeCursor = 0;
                    }
                }
            }
            return false;
        }
        outputs = null;
        if (!ready.isEmpty()) {
            firing = recipes.get(ready.removeFirst());
            outputs = firing.outputs().keySet().iterator();
            return false;
        }
        if (compiler == null) return complete = true;
        blocked = force ? !produced.contains(target) && !external.contains(target) : !available(target, 1);
        checking = required.iterator();
        return checkRequirements(verifyTarget);
    }

    private boolean readInputs() {
        int id = indexing - 1;
        while (inputs.hasNext()) {
            budget.operation(PlanningBudget.Operation.SCAN, 1);
            var input = inputs.next();
            K key = input.getKey();
            if (!available(key, input.getValue())) {
                if (sharedIndex == null) {
                    reserve(80);
                    consumers.computeIfAbsent(key, ignored -> new ArrayList<>()).add(id);
                }
                waiting[id]++;
            }
            if (!budget.continueTurn() && inputs.hasNext()) return false;
        }
        inputs = null;
        if (waiting[id] == 0) ready.add(id);
        else inaccessible++;
        return false;
    }

    private boolean checkRequirements(boolean verifyTarget) {
        // The closure is a relaxation. A single unreachable requirement
        // settles the negative, irrespective of the remaining seeds.
        while (!blocked && checking.hasNext()) {
            budget.operation(PlanningBudget.Operation.SCAN, 1);
            if (!available(checking.next(), 1)) blocked = true;
            if (!blocked && !budget.continueTurn() && checking.hasNext()) return false;
        }
        checking = null;
        if (!blocked && verifyTarget) {
            prefix = FirstProduction.begin(compiler, target, stock, external, excluded, budget);
            if (prefix != null) return false;
        }
        return finish();
    }

    // The current closure keeps its own stock, flags and material
    // order. A cache miss can prepare structure for a future request
    // only after the current verdict no longer needs more workspace.
    private boolean finish() {
        if (building == null && sharedIndex == null)
            building = GraphCatalogIndex.Builder.start(compiler, budget);
        if (building != null && !building.prepare()) return false;
        building = null;
        complete = true;
        return true;
    }

    private void wake(int id) {
        budget.operation(PlanningBudget.Operation.SCAN, 1);
        if (--waiting[id] == 0) {
            inaccessible--;
            ready.add(id);
        }
    }

    private K wakingKey;

    private boolean available(K key, long amount) {
        return stock.getOrDefault(key, 0L) >= amount || external.contains(key) || unbounded.contains(key);
    }

    private void reserve(long bytes) {
        budget.reserve(bytes);
        memory += bytes;
    }

    boolean blocked() {
        if (compiler == null) throw new IllegalStateException("Projected closure has no target verdict");
        if (!complete) throw new IllegalStateException("Missing stock analysis is incomplete");
        return blocked;
    }

    boolean hasInaccessible() {
        if (!complete || closed) throw new IllegalStateException("No completed closure");
        return inaccessible != 0;
    }

    boolean inaccessible(int recipe) {
        if (!complete || closed) throw new IllegalStateException("No completed closure");
        return waiting[recipe] > 0;
    }

    Set<String> unreachableRecipes() {
        if (!complete) throw new IllegalStateException("Missing stock analysis is incomplete");
        Set<String> result = new HashSet<>();
        for (int i = 0; i < recipes.size(); i++) {
            budget.operation(PlanningBudget.Operation.SCAN, 1);
            if (waiting[i] > 0) result.add(recipes.get(i).id());
        }
        return Set.copyOf(result);
    }

    @Override
    public void close() {
        if (closed) return;
        if (prefix != null) { prefix.close(); prefix = null; }
        if (building != null) building.close();
        building = null;
        budget.release(memory);
        memory = 0;
        closed = true;
    }
}
