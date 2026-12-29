// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.AbstractList;
import java.util.List;
import java.util.Objects;
import java.util.RandomAccess;

/**
 * Persistent order of flat witnesses. A publication shares the previous prefix,
 * including the paid physical words, but never the mutable search cursor.
 * Joining disjoint prefixes and removing a dominated range copy only boundary
 * paths. Redaction is a view, including for publishers on the last work unit.
 */
final class ReceiptOptions<K> extends AbstractList<GraphPlan<K>> implements RandomAccess {
    private static final ReceiptOptions<?> EMPTY = new ReceiptOptions<>();

    private final ReceiptOptions<K> left, right;
    private final GraphPlan<K> value;
    private final int count, height;
    private final long bytes, largest, sample;
    private final boolean restricted;

    private ReceiptOptions() {
        left = right = null;
        value = null;
        bytes = largest = sample = count = height = 0;
        restricted = false;
    }

    private ReceiptOptions(GraphPlan<K> option) {
        if (!option.alternatives().isEmpty()) throw new IllegalArgumentException("Nested refill frontier");
        left = right = null;
        value = option;
        count = height = 1;
        // A result shell and index nodes, material maps and immutable binding
        // table. Recipes themselves belong to the shared catalogue.
        bytes = 512L + 192L * option.recipes().size()
                + 160L * ((long) option.missingExact().size() + option.initialExact().size() + option.seeds().size());
        largest = bytes;
        sample = ReceiptAmounts.sample(option.missingExact()) ^ Long.rotateLeft(ReceiptAmounts.sample(option.initialExact()), 31);
        restricted = false;
    }

    private ReceiptOptions(ReceiptOptions<K> first, ReceiptOptions<K> second) {
        left = first;
        right = second;
        value = null;
        count = Math.addExact(first.count, second.count);
        height = 1 + Math.max(first.height, second.height);
        bytes = Math.addExact(first.bytes, second.bytes);
        largest = Math.max(first.largest, second.largest);
        sample = first.larger(second) ? first.sample : second.sample;
        restricted = false;
    }

    private ReceiptOptions(ReceiptOptions<K> original) {
        left = original.left;
        right = original.right;
        value = original.value;
        count = original.count;
        height = original.height;
        bytes = original.bytes;
        largest = original.largest;
        sample = original.sample;
        restricted = true;
    }

    @SuppressWarnings("unchecked")
    static <K> ReceiptOptions<K> empty() { return (ReceiptOptions<K>) EMPTY; }

    static <K> ReceiptOptions<K> copy(List<GraphPlan<K>> source) {
        if (source instanceof ReceiptOptions<K> list) return list;
        return build(source.iterator(), source.size());
    }

    private static <K> ReceiptOptions<K> build(java.util.Iterator<GraphPlan<K>> values, int n) {
        if (n == 0) return empty();
        if (n == 1) return new ReceiptOptions<>(values.next());
        return new ReceiptOptions<>(build(values, n / 2), build(values, n - n / 2));
    }

    static <K> ReceiptOptions<K> restricted(List<GraphPlan<K>> source) { return copy(source).redact(); }

    private ReceiptOptions<K> redact() {
        return restricted || count == 0 ? this : new ReceiptOptions<>(this);
    }

    @Override public int size() { return count; }

    @Override public GraphPlan<K> get(int index) {
        Objects.checkIndex(index, count);
        var node = this;
        boolean redact = false;
        while (node.value == null) {
            redact |= node.restricted;
            if (index < node.left.count) node = node.left;
            else {
                index -= node.left.count;
                node = node.right;
            }
        }
        return redact || node.restricted ? node.value.restrictedChoice() : node.value;
    }

    ReceiptOptions<K> append(GraphPlan<K> option) { return concat(new ReceiptOptions<>(option)); }

    private ReceiptOptions<K> first() { return restricted ? left.redact() : left; }
    private ReceiptOptions<K> last() { return restricted ? right.redact() : right; }

    ReceiptOptions<K> concat(ReceiptOptions<K> other) {
        if (count == 0) return other;
        if (other.count == 0) return this;
        if (height > other.height + 1) return balance(first(), last().concat(other));
        if (other.height > height + 1) return balance(concat(other.first()), other.last());
        return new ReceiptOptions<>(this, other);
    }

    private static <K> ReceiptOptions<K> balance(ReceiptOptions<K> a, ReceiptOptions<K> b) {
        if (a.height > b.height + 1) {
            var x = a.first();
            var y = a.last();
            if (x.height >= y.height) return new ReceiptOptions<>(x, new ReceiptOptions<>(y, b));
            return new ReceiptOptions<>(new ReceiptOptions<>(x, y.first()), new ReceiptOptions<>(y.last(), b));
        }
        if (b.height > a.height + 1) {
            var x = b.first();
            var y = b.last();
            if (x.height <= y.height) return new ReceiptOptions<>(new ReceiptOptions<>(a, x), y);
            return new ReceiptOptions<>(new ReceiptOptions<>(a, x.first()), new ReceiptOptions<>(x.last(), y));
        }
        return new ReceiptOptions<>(a, b);
    }

    ReceiptOptions<K> range(int from, int to) {
        Objects.checkFromToIndex(from, to, count);
        if (from == to) return empty();
        if (from == 0 && to == count) return this;
        if (to <= left.count) return first().range(from, to);
        if (from >= left.count) return last().range(from - left.count, to - left.count);
        return first().range(from, left.count).concat(last().range(0, to - left.count));
    }

    private boolean larger(ReceiptOptions<K> other) {
        return largest > other.largest || largest == other.largest && sample > other.sample;
    }

    private ReceiptOptions<K> shed() {
        if (value != null) return empty();
        return left.larger(right) ? first().shed().concat(last()) : first().concat(last().shed());
    }

    private ReceiptOptions<K> fitting(long room) {
        if (bytes <= room) return this;
        // For an incremental admission exactly one eviction suffices. Prefer
        // more representatives, breaking size ties independently of arrival.
        if (bytes - largest <= room) return shed();
        // A bulk import may exceed the available space by many records.
        // Share a fitting range instead of rebuilding the entire tree.
        if (left.bytes > room) return first().fitting(room);
        return first().concat(last().fitting(room - left.bytes));
    }

    /** One account per growing archive. Borrowed input belongs to the caller.
     * The winning witness is mandatory and lives outside this optional account. */
    static final class Storage implements AutoCloseable {
        private final PlanningBudget budget;
        private long borrowed = -1, held;
        private boolean limited;

        Storage(PlanningBudget budget) { this.budget = budget; }

        <K> GraphPlan<K> retain(GraphPlan<K> incumbent, GraphPlan<K> next) {
            if (next == null) return null;
            if (borrowed == -1) borrowed = incumbent == null ? 0 : copy(incumbent.alternatives()).bytes;
            var options = copy(next.alternatives());
            long wanted = Math.max(0, options.bytes - borrowed);
            if (wanted > held && !budget.tryReserveSpare(wanted - held)) {
                long extra = Math.min(wanted - held, budget.availableBytes());
                var kept = options.fitting(borrowed + held + extra);
                long cost = kept.bytes - borrowed - held;
                if (cost > 0) {
                    if (budget.tryReserveSpare(cost)) held += cost;
                    else kept = options.fitting(borrowed + held);
                }
                if (!limited && kept != options) budget.note("refill_archive", "memory_limited");
                limited |= kept != options;
                next = next.alternativesCompared() ? next.comparedAlternatives(kept) : next.withAlternatives(kept);
                wanted = Math.max(0, kept.bytes - borrowed);
            }
            if (held > wanted) budget.release(held - wanted);
            held = wanted;
            return limited ? next.withLimitedAlternatives() : next;
        }

        @Override public void close() {
            budget.release(held);
            held = 0;
        }
    }
}
