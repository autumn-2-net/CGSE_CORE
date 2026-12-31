// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Single signed incidence index for bound propagation and rounding locks. */
final class CountColumns {
    record Incidence(int row, BigInteger coefficient) {}

    private final List<Incidence>[] sides;

    @SuppressWarnings("unchecked")
    CountColumns(int variables) {
        sides = (List<Incidence>[]) new List<?>[Math.multiplyExact(variables, 2)];
    }

    static int boundKey(int variable, boolean minimum) {
        return variable * 2 + (minimum ? 1 : 0);
    }

    void add(int row, Map.Entry<Integer, BigInteger> term) {
        int sign = term.getValue().signum();
        if (sign == 0) return;
        int key = boundKey(term.getKey(), sign > 0);
        // Imported rows can arrive before the original variables are indexed.
        if (sides[key] == null) sides[key] = new ArrayList<>(1);
        sides[key].add(new Incidence(row, term.getValue()));
    }

    List<Incidence> side(int key) { return sides[key] == null ? List.of() : sides[key]; }

    /** All rows of either sign. Newly imported cuts may precede the
     * original rows in storage. This traversal is for invalidation only. */
    int row(int variable, int position) {
        int first = boundKey(variable, false);
        var negative = side(first);
        if (position < negative.size()) return negative.get(position).row();
        int next = position - negative.size();
        var positive = side(first + 1);
        return next < positive.size() ? positive.get(next).row() : -1;
    }
}
