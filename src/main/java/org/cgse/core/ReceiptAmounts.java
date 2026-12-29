// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Private receipt builder. Each already charged insertion maintains a
 * permutation-invariant witness of inequality. A strict per-key reduction
 * always changes the exact sum, even for colliding keys and wide amounts.
 * Neither the sum nor the checksum orders two bills or proves equality.
 */
final class ReceiptAmounts<K, V extends Number> extends AbstractMap<K, V> {
    private final Map<K, V> entries = new LinkedHashMap<>();
    private final Map<K, V> view = Collections.unmodifiableMap(entries);
    private boolean sealed;
    private BigInteger total = BigInteger.ZERO;
    private long checksum;

    private void account(Object key, V value, boolean add) {
        var n = value instanceof BigInteger exact ? exact : BigInteger.valueOf(value.longValue());
        total = add ? total.add(n) : total.subtract(n);
        long term = (long) Objects.hashCode(key) << 32 | Integer.toUnsignedLong(n.hashCode());
        term ^= term >>> 33;
        term *= 0xff51afd7ed558ccdL;
        term ^= term >>> 33;
        checksum += add ? term : -term;
    }

    @Override public V put(K key, V value) {
        if (sealed) throw new UnsupportedOperationException();
        V old = entries.put(key, value);
        if (old != null) account(key, old, false);
        account(key, value, true);
        return old;
    }

    @Override public V remove(Object key) {
        if (sealed) throw new UnsupportedOperationException();
        V old = entries.remove(key);
        if (old != null) account(key, old, false);
        return old;
    }

    @Override public int size() { return entries.size(); }
    @Override public boolean containsKey(Object key) { return entries.containsKey(key); }
    @Override public V get(Object key) { return entries.get(key); }
    @Override public Set<Entry<K, V>> entrySet() { return view.entrySet(); }

    static <K, V> Map<K, V> freeze(Map<K, V> builder) {
        if (builder instanceof ReceiptAmounts<?, ?> indexed) {
            indexed.sealed = true;
            return builder;
        }
        return Collections.unmodifiableMap(builder);
    }

    static boolean distinct(Map<?, ?> a, Map<?, ?> b) {
        if (a == b) return false;
        if (a.size() != b.size()) return true;
        if (a.size() == 1) {
            var x = a.entrySet().iterator().next();
            var y = b.entrySet().iterator().next();
            return !x.getValue().equals(y.getValue()) || !Objects.equals(x.getKey(), y.getKey());
        }
        return a instanceof ReceiptAmounts<?, ?> x && b instanceof ReceiptAmounts<?, ?> y &&
                (x.checksum != y.checksum || !x.total.equals(y.total));
    }

    /** Stable tie-break between equally large optional records on real
     * allocation failure. Neither dominance nor equality follows from it. */
    static long sample(Map<?, ?> map) {
        return map instanceof ReceiptAmounts<?, ?> a ? a.checksum : map.size();
    }
}
