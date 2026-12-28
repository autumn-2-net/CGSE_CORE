// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Return paths in the selected physical word. An input may be read
 * without becoming an output, including when another available route
 * happens to manufacture that same key.
 */
final class SeedLoops<K> {
    private final Map<K, List<GraphRecipe<K>>> producers = new HashMap<>();
    private final Deque<K> todo = new ArrayDeque<>();
    private final Set<K> walked = new HashSet<>();
    private K root;
    private Iterator<K> keys;
    private Map<K, BigInteger> lost;

    void include(GraphRecipe<K> recipe) {
        for (K key : recipe.executionOutputs().keySet())
            producers.computeIfAbsent(key, ignored -> new ArrayList<>()).add(recipe);
    }

    boolean produces(K key) {
        return producers.containsKey(key);
    }

    // The index and traversal workspace are reused for every
    // material query on this word.
    static long indexBytes(GraphRecipe<?> row) {
        return 80L + 192L * row.executionOutputs().size() + 64L * row.inputs().size();
    }

    boolean inspect(SequenceSummary<K> fold, Map<K, Long> retained, Set<K> external, PlanningBudget budget) {
        if (keys == null) keys = fold.required().keySet().iterator();
        if (root != null) {
            K key = root;
            if (advance(budget)) {
                if (lost == null) lost = new LinkedHashMap<>();
                lost.put(key, fold.required(key));
            }
        } else if (keys.hasNext()) {
            K key = keys.next();
            if (!external.contains(key) && produces(key) && fold.delta(key).signum() >= 0 &&
                    fold.required(key).compareTo(BigInteger.valueOf(retained.getOrDefault(key, 0L))) > 0)
                begin(key);
        } else return true;
        return false;
    }

    Map<K, BigInteger> additional() { return lost == null ? Map.of() : lost; }

    K pending() {
        return root;
    }

    void begin(K key) {
        root = key;
        todo.add(key);
        walked.clear();
        walked.add(key);
    }

    /** Advance one vertex. A positive answer closes the current query. */
    boolean advance(PlanningBudget budget) {
        if (todo.isEmpty()) {
            root = null;
            return false;
        }
        K key = todo.removeFirst();
        for (GraphRecipe<K> recipe : producers.getOrDefault(key, List.of())) {
            for (K input : recipe.inputs().keySet()) {
                budget.check();
                if (input.equals(root)) {
                    root = null;
                    todo.clear();
                    return true;
                }
                if (walked.add(input)) todo.add(input);
            }
        }
        return false;
    }
}
