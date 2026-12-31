// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Planning estimates and suffix funding requirements, without physical inventory access. */
public final class PlanningInventory {

    private PlanningInventory() {}

    // Dominance and per-key proof attempts short-circuit and charge
    // visited terms. Preserve encounter order across a freeze, including
    // seed handoffs from region scheduling. Do not normalize proof inputs.
    static <K, V> Map<K, V> orderedCopy(Map<K, V> source) {
        var entries = source.entrySet().iterator();
        if (!entries.hasNext()) return Map.of();
        var entry = entries.next();
        if (!entries.hasNext()) return Map.of(entry.getKey(), entry.getValue());
        var copy = new LinkedHashMap<K, V>();
        while (true) {
            copy.put(Objects.requireNonNull(entry.getKey()), Objects.requireNonNull(entry.getValue()));
            if (!entries.hasNext()) return Collections.unmodifiableMap(copy);
            entry = entries.next();
        }
    }

    /**
     * Immutable planning input. Map access is the bounded one-transfer view;
     * material balances use exactAmount/exactAmounts. Preserve this snapshot
     * when passing it to another planning operation (do not copy its long view).
     */
    @SuppressWarnings("unchecked")
    public static <K> Map<K, Long> exactSnapshot(Map<K, ? extends Number> source) {
        if (source instanceof FrozenAmounts<?> frozen) return (Map<K, Long>) frozen;
        var result = new ExactBuilder<K>();
        source.forEach(result::add);
        return result.freeze();
    }

    /** Build an ordered exact snapshot from distinct keys, including across worker turns. */
    static final class ExactBuilder<K> {
        private Map<K, Long> values = new LinkedHashMap<>();
        private Map<K, BigInteger> wide = new LinkedHashMap<>();

        void add(K key, Number number) {
            if (values == null) throw new IllegalStateException("Closed inventory");
            Objects.requireNonNull(key);
            BigInteger count = ExactAmounts.of(number);
            if (count.signum() == 0) return;
            values.put(key, ExactAmounts.capped(count));
            if (count.compareTo(ExactAmounts.LONG_MAX) > 0) wide.put(key, count);
        }

        Map<K, Long> freeze() {
            if (values == null) throw new IllegalStateException("Closed inventory");
            var result = new FrozenAmounts<>(Collections.unmodifiableMap(values), Collections.unmodifiableMap(wide));
            values = null;
            wide = null;
            return result;
        }
    }

    public static BigInteger exactAmount(Map<?, Long> stock, Object key) {
        if (stock instanceof FrozenAmounts<?> frozen) {
            BigInteger wide = frozen.wide.get(key);
            if (wide != null) return wide;
        }
        return BigInteger.valueOf(stock.getOrDefault(key, 0L));
    }

    public static <K> Map<K, BigInteger> exactAmounts(Map<K, Long> stock) {
        Map<K, BigInteger> result = new LinkedHashMap<>();
        // Validate each ownership source before merging or excluding a key.
        // A negative forecast cannot be hidden by stock in the wide path.
        var wide = stock instanceof FrozenAmounts<?> frozen ? frozen.wide : null;
        stock.forEach((key, value) -> {
            Objects.requireNonNull(key);
            CheckedAmounts.nonNegative(value);
            var exact = wide == null ? null : wide.get(key);
            result.put(key, exact == null ? BigInteger.valueOf(value) : exact);
        });
        return Collections.unmodifiableMap(result);
    }

    public static boolean hasWideAmounts(Map<?, Long> stock) {
        return stock instanceof FrozenAmounts<?> frozen && !frozen.wide.isEmpty();
    }

    static <K> boolean sameAmounts(Map<K, Long> left, Map<K, Long> right) {
        if (left == right) return true;
        if (!left.equals(right)) return false;
        // FrozenAmounts contains precisely the corrections to the capped
        // transfer view. Never materialize both inventories for one overflow.
        if (!hasWideAmounts(left)) return !hasWideAmounts(right);
        return right instanceof FrozenAmounts<?> other && ((FrozenAmounts<?>) left).wide.equals(other.wide);
    }

    /** A saturated transfer can hide different physical amounts. Do not
     * certify a mutable BigInteger subclass across a handoff. */
    static boolean sameExact(BigInteger left, BigInteger right) {
        return left.getClass() == BigInteger.class && right.getClass() == BigInteger.class && left.equals(right);
    }

    static <K> boolean matchesEntry(Map<K, Long> prior, Map<K, Long> current, K key) {
        Long value = prior.get(key);
        return value != null && value.equals(current.get(key)) && (value != Long.MAX_VALUE ||
                sameExact(exactAmount(prior, key), exactAmount(current, key)));
    }

    /** Caller owns the two frozen snapshots and has checked the sizes.
     * Charge only entries reached, including a throwing or mismatching key. */
    static <K> boolean matchesBatch(Map<K, Long> prior, Map<K, Long> current, Iterator<K> keys,
                                    PlanningBudget budget) {
        // A key can call back into the host. Poll at least once per unit
        // even when the active grant is much larger than one unit.
        int limit = budget.scanBatch(PlanningBudget.WORK_SCALE /
                PlanningBudget.operationTicks(PlanningBudget.Operation.SCAN, 0));
        int visits = 0;
        try {
            do {
                visits++;
                if (!matchesEntry(prior, current, keys.next())) return false;
            } while (visits < limit && keys.hasNext());
            return true;
        } finally {
            budget.recordCacheScans(visits);
        }
    }

    static <K> Map<K, Long> withAmount(Map<K, Long> source, K key, BigInteger amount) {
        var changes = new Changes<>(source);
        changes.set(key, amount);
        return changes.finish();
    }

    public static <K> Map<K, Long> availability(Map<K, Long> network, Map<K, Long> forecast) {
        return availability(network, forecast, null);
    }

    /** Capture once; continuations can share this owned, read-only value without copying it again. */
    static <K> Map<K, Long> snapshot(Map<K, Long> source) {
        if (source instanceof FrozenAmounts<?>) return source;
        return new FrozenAmounts<>(GraphRecipe.amounts(source), Map.of());
    }

    // A purely emitted target may first acquire its proof ID in this set.
    // Keep the caller's order so two such targets remain distinguishable.
    static <K> Set<K> externalSnapshot(Set<K> source, K target) {
        if (source instanceof OrderedExternal<?>) return source;
        if (source.size() < 2 || !source.contains(target)) return Set.copyOf(source);
        var ordered = new LinkedHashSet<K>();
        for (K key : source) ordered.add(Objects.requireNonNull(key));
        return new OrderedExternal<>(ordered);
    }

    /** Share the same captured order through routing, compilation and proof. */
    private static final class OrderedExternal<K> extends AbstractSet<K> {
        private final Set<K> keys;
        private OrderedExternal(Set<K> owned) { keys = Collections.unmodifiableSet(owned); }
        @Override public Iterator<K> iterator() { return keys.iterator(); }
        @Override public int size() { return keys.size(); }
        @Override public boolean contains(Object key) { return keys.contains(key); }
    }

    // Retained seeds must coexist in one physical ledger. Unlike stock,
    // they cannot be paid in installments by the execution adapter.
    static <K> Map<K, Long> seeds(Map<K, Long> source) {
        if (hasWideAmounts(source)) throw new IllegalArgumentException("Seed exceeds runtime inventory range");
        return snapshot(source);
    }

    static <K> Map<K, Long> availability(Map<K, Long> network, Map<K, Long> forecast, K excluded) {
        if (excluded == null && network instanceof FrozenAmounts<?> && forecast.isEmpty()) return network;
        if (hasWideAmounts(network) || hasWideAmounts(forecast)) {
            Map<K, BigInteger> exact = new LinkedHashMap<>(exactAmounts(network));
            exactAmounts(forecast).forEach((key, count) -> exact.merge(key, count, BigInteger::add));
            if (excluded != null) exact.remove(excluded);
            return exactSnapshot(exact);
        }
        Map<K, Long> result = new LinkedHashMap<>();
        network.forEach((key, count) -> {
            Objects.requireNonNull(key);
            CheckedAmounts.nonNegative(count);
            if (count != 0) result.put(key, count);
        });
        // Decide overflow from the two captured values in this merge.
        // A preliminary lookup can observe a different inventory revision.
        Map<K, BigInteger> wide = new LinkedHashMap<>();
        forecast.forEach((key, count) -> {
            Objects.requireNonNull(key);
            CheckedAmounts.nonNegative(count);
            if (count == 0) return;
            long stored = result.getOrDefault(key, 0L);
            if (count > Long.MAX_VALUE - stored) {
                wide.put(key, BigInteger.valueOf(stored).add(BigInteger.valueOf(count)));
                result.put(key, Long.MAX_VALUE);
            } else result.put(key, stored + count);
        });
        if (excluded != null) {
            result.remove(excluded);
            wide.remove(excluded);
        }
        return new FrozenAmounts<>(Collections.unmodifiableMap(result), wide.isEmpty() ? Map.of() : Collections.unmodifiableMap(wide));
    }

    /**
     * Sparse changes to one stable planning snapshot. Readers never observe
     * intermediate balances. Unchanged keys (including wide counts) retain
     * their original order and storage. The source lives at least as long
     * as the projection and must not be mutated while it is borrowed.
     */
    static final class Changes<K> {
        private final Overlay<K, Long> values;
        private final Overlay<K, BigInteger> wide;
        private boolean closed;

        Changes(Map<K, Long> stock) {
            values = new Overlay<>(stock);
            wide = new Overlay<>(stock instanceof FrozenAmounts<K> snapshot ? snapshot.wide : Map.of());
        }

        void add(K key, BigInteger amount) {
            if (amount.signum() <= 0) throw new IllegalArgumentException("Invalid credit");
            var initial = wide.get(key);
            if (initial == null) initial = BigInteger.valueOf(values.getOrDefault(key, 0L));
            set(key, initial.add(amount));
        }

        void set(K key, BigInteger amount) {
            if (closed) throw new IllegalStateException("Closed inventory projection");
            Objects.requireNonNull(key);
            if (amount.signum() < 0) throw new IllegalArgumentException("Negative quantity");
            values.write(key, amount.signum() == 0 ? null : ExactAmounts.capped(amount));
            if (amount.bitLength() > 63) wide.write(key, amount);
            else if (wide.containsKey(key)) wide.write(key, null);
        }

        Map<K, Long> finish() {
            if (closed) throw new IllegalStateException("Closed inventory projection");
            closed = true;
            return new FrozenAmounts<>(values, wide);
        }
    }

    /** Substitute one existing row without rebuilding a frozen binding table
     * or changing its encounter order. Never add an unused binding to a word. */
    static <K, V> Map<K, V> replace(Map<K, V> base, K key, V value) {
        if (!base.containsKey(key)) return base;
        var result = new Overlay<>(base);
        result.write(key, Objects.requireNonNull(value));
        return Collections.unmodifiableMap(result);
    }

    private static final class Overlay<K, V> extends AbstractMap<K, V> {
        private final Map<K, V> base;
        // A null replacement shadows a previously positive entry.
        private final Map<K, V> changes = new LinkedHashMap<>();
        private int added;

        Overlay(Map<K, V> base) { this.base = base; }

        void write(K key, V value) {
            added += (value != null ? 1 : 0) - (containsKey(key) ? 1 : 0);
            changes.put(key, value);
        }

        @Override public V get(Object key) {
            return changes.containsKey(key) ? changes.get(key) : base.get(key);
        }

        @Override public boolean containsKey(Object key) { return get(key) != null; }
        @Override public int size() { return base.size() + added; }

        @Override public Set<Entry<K, V>> entrySet() {
            return new AbstractSet<>() {
                @Override public int size() { return Overlay.this.size(); }
                @Override public Iterator<Entry<K, V>> iterator() {
                    var original = base.keySet().stream().filter(Overlay.this::containsKey);
                    var extra = changes.keySet().stream().filter(k -> !base.containsKey(k) && changes.get(k) != null);
                    return java.util.stream.Stream.concat(original, extra)
                            .map(k -> Map.entry(k, get(k))).iterator();
                }
            };
        }
    }

    static final class FrozenAmounts<K> extends AbstractMap<K, Long> {
        private final Map<K, Long> values;
        private final Map<K, BigInteger> wide;

        private FrozenAmounts(Map<K, Long> values, Map<K, BigInteger> wide) {
            this.values = values;
            this.wide = wide;
        }

        @Override
        public Set<Entry<K, Long>> entrySet() {
            return values.entrySet();
        }

        /** Reuse the frozen key view. AbstractMap would wrap every value
         * entry just to read its key while matching an inventory. */
        @Override
        public Set<K> keySet() {
            return values.keySet();
        }

        @Override
        public Long get(Object key) {
            return values.get(key);
        }

        @Override
        public Long getOrDefault(Object key, Long fallback) {
            return values.getOrDefault(key, fallback);
        }

        @Override
        public boolean containsKey(Object key) {
            return values.containsKey(key);
        }

        @Override
        public int size() {
            return values.size();
        }
    }

    /** Subtract prior ownership before converting each new transfer to long. */
    public static <K> Requirements<K> requirements(Map<K, Long> initial, Map<K, Long> forecast, Map<K, Long> external) {
        Map<K, Long> needed = new LinkedHashMap<>(), emitted = new LinkedHashMap<>();
        // A bounded demand also bounds both contributions, even if the
        // available stock has a larger exact balance.
        if (hasWideAmounts(initial)) {
            initial.forEach((key, count) -> {
                var extra = exactAmount(initial, key).subtract(ExactAmounts.of(exactAmount(forecast, key)));
                if (extra.signum() <= 0) return;
                var supplied = extra.min(ExactAmounts.of(exactAmount(external, key)));
                if (supplied.signum() > 0) emitted.put(key, supplied.longValueExact());
                if (extra.compareTo(supplied) > 0) needed.put(key, extra.subtract(supplied).longValueExact());
            });
        } else {
            initial.forEach((key, count) -> {
                long extra = CheckedAmounts.nonNegative(count) - CheckedAmounts.nonNegative(forecast.getOrDefault(key, 0L));
                if (extra <= 0) return;
                long supplied = Math.min(extra, CheckedAmounts.nonNegative(external.getOrDefault(key, 0L)));
                if (supplied > 0) emitted.put(key, supplied);
                if (extra > supplied) needed.put(key, extra - supplied);
            });
        }
        return new Requirements<>(needed, emitted);
    }

    public record Requirements<K>(Map<K, Long> needed, Map<K, Long> emitted) {}
}
