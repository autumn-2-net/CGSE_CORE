// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** One ordered id index serves binding lookup, proof translation and handoff.
 * The recipe list and column map are frozen together at closure publication. */
final class CountBindings<K> extends AbstractMap<String, GraphRecipe<K>> {
    final Map<String, Integer> columns;
    private final List<GraphRecipe<K>> recipes;

    CountBindings(List<GraphRecipe<K>> recipes, Map<String, Integer> columns) {
        this.recipes = recipes;
        this.columns = Collections.unmodifiableMap(columns);
    }

    @Override public int size() { return columns.size(); }
    @Override public boolean containsKey(Object key) { return columns.containsKey(key); }
    @Override public Set<String> keySet() { return columns.keySet(); }
    @Override public Collection<GraphRecipe<K>> values() { return recipes; }

    @Override public GraphRecipe<K> get(Object key) {
        var column = columns.get(key);
        return column == null ? null : recipes.get(column);
    }

    @Override public Set<Entry<String, GraphRecipe<K>>> entrySet() {
        return new AbstractSet<>() {
            @Override public int size() { return recipes.size(); }
            @Override public Iterator<Entry<String, GraphRecipe<K>>> iterator() {
                var rows = recipes.iterator();
                return new Iterator<>() {
                    @Override public boolean hasNext() { return rows.hasNext(); }
                    @Override public Entry<String, GraphRecipe<K>> next() {
                        var recipe = rows.next();
                        return Map.entry(recipe.id(), recipe);
                    }
                };
            }
        };
    }
}
