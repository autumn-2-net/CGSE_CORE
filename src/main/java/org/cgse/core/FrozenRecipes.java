// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** Immutable recipe order without retaining a compiler or its lookup tables. */
final class FrozenRecipes<K> extends AbstractList<GraphRecipe<K>> implements RandomAccess {
    private final List<GraphRecipe<K>> values;

    private FrozenRecipes(List<GraphRecipe<K>> values) { this.values = values; }

    /** Transfer a private random-access builder with non-null entries. Its owner must never mutate it again. */
    static <K> List<GraphRecipe<K>> owned(List<GraphRecipe<K>> values) {
        return new FrozenRecipes<>(values);
    }

    /** An arbitrary collection, including an unmodifiable view, still needs a defensive snapshot. */
    static <K> List<GraphRecipe<K>> freeze(Collection<GraphRecipe<K>> values) {
        if (values instanceof FrozenRecipes<K> frozen) return frozen;
        if (values instanceof GraphRecipeCatalog<K> catalog) return catalog.fixedRecipes();
        return List.copyOf(values);
    }

    @Override public GraphRecipe<K> get(int index) { return values.get(index); }
    @Override public int size() { return values.size(); }
}
