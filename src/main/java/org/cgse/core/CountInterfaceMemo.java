// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * One immutable interface per block. An entry can designate a pending
 * computation as well as a completed one. Buckets are append-only: a
 * competing tuple may settle the same key while a comparison is suspended.
 */
final class CountInterfaceMemo<T> {
    private record Entry<T>(BigInteger[] key, T value) {}
    private final Map<Integer, List<Entry<T>>> rows = new HashMap<>();
    private final Set<Integer> parameters;

    CountInterfaceMemo(Set<Integer> parameters) {
        this.parameters = parameters;
    }

    final class Match {
        private final BigInteger[] key = new BigInteger[parameters.size()];
        private final Iterator<Integer> ids = parameters.iterator();
        private int hash = 1, copied, index, compared;
        private List<Entry<T>> candidates;
        private long bytes = minimumBytes();
        private T result;

        boolean emptyBlock() { return rows.isEmpty(); }
        long minimumBytes() { return 64L * key.length; }
        long bytes() { return bytes; }
        T result() { return result; }

        boolean step(BigInteger[] assignment, PlanningBudget budget) {
            do {
                budget.cacheScan();
                if (copied < key.length) {
                    BigInteger value = assignment[ids.next()];
                    key[copied++] = value;
                    hash = 31 * hash + value.hashCode();
                    bytes += (value.bitLength() + 7L) / 8;
                } else {
                    if (candidates == null) candidates = rows.get(hash);
                    if (candidates == null || index == candidates.size()) return true;
                    var entry = candidates.get(index);
                    if (key.length != 0 && !entry.key()[compared].equals(key[compared])) {
                        index++;
                        compared = 0;
                    } else if (++compared >= key.length) {
                        result = entry.value();
                        return true;
                    }
                }
            } while (budget.continueTurn());
            return false;
        }

        /** Called on the owning cursor in the same visit as the completed miss. */
        void attach(T value) {
            rows.computeIfAbsent(hash, ignored -> new ArrayList<>()).add(new Entry<>(key, value));
        }
    }
}
