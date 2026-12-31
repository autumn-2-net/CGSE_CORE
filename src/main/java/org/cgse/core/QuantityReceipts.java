// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;

/**
 * Non-negative prices checked on all producers in a compiler's allowed
 * domain. A receipt also retains the actual positive-price coordinates
 * of a strict deficit. Comparing against this box reuses an answer. A
 * different stock mix may require a new dot product, which is search.
 */
final class QuantityReceipts<K> {
    record Term<K>(K key, BigInteger price, BigInteger opening, BigInteger goal) {}
    private record Receipt<K>(List<String> excluded, List<Term<K>> terms, long bytes) {
        long weight() { return (long) excluded.size() + terms.size(); }
    }

    // The previous compiler allowed 16 * (128 + 192) * 192 bytes of
    // receipts. Bound retained bytes directly, including very wide prices.
    private static final long LIMIT = 960L << 10;
    private final GraphCompiler<K> owner;
    private final NavigableMap<Long, Receipt<K>> receipts = new TreeMap<>();
    private ConservationPorts<K> ports;
    private long portHits, portMisses, portEvictions;
    private long bytes, weight, hits, misses, evictions;
    private volatile long sequence;

    QuantityReceipts(GraphCompiler<K> owner) {
        this.owner = owner;
    }

    List<GraphRecipe<K>> domain() { return owner.catalog(); }

    synchronized boolean present() { return !receipts.isEmpty(); }
    long version() { return sequence; }

    synchronized void metrics(Map<String, GraphCompiler.CacheEntry> into) {
        into.put("quantity_certificate", new GraphCompiler.CacheEntry(receipts.size(), weight, bytes, hits, misses, evictions));
        into.put("conservation_ports", new GraphCompiler.CacheEntry(ports == null ? 0 : 1, ports == null ? 0 : ports.portCount(),
                ports == null ? 0 : ports.bytes(), portHits, portMisses, portEvictions));
    }

    ConservationPorts<K> ports(K target, PlanningBudget budget) {
        try {
            budget.cacheScan();
            ConservationPorts<K> snapshot;
            synchronized (this) { snapshot = ports; }
            if (snapshot != null && snapshot.matches(domain(), target)) {
                synchronized (this) { portHits++; }
                return snapshot;
            }
        } catch (RuntimeException failure) {
            budget.failedLookup("conservation_ports", failure);
        }
        synchronized (this) { portMisses++; }
        return null;
    }

    synchronized boolean retain(ConservationPorts<K> index) {
        // Structural reuse never evicts a verified receipt.
        if (index.bytes() > LIMIT - bytes) return false;
        if (ports != null) portEvictions++;
        ports = index;
        return true;
    }

    private synchronized void retain(Receipt<K> receipt) {
        if (receipt.bytes > LIMIT - bytes) {
            var oldest = receipts.firstEntry().getValue();
            // At most one removal. A speculative large copy cannot flush a
            // whole set of smaller certificates or require a sweep at handoff.
            if (receipt.bytes > LIMIT - (bytes - oldest.bytes)) return;
            receipts.pollFirstEntry();
            bytes -= oldest.bytes;
            weight -= oldest.weight();
            evictions++;
        }
        if (ports != null && ports.bytes() > LIMIT - bytes - receipt.bytes) {
            ports = null;
            portEvictions++;
        }
        receipts.put(sequence + 1, receipt);
        bytes += receipt.bytes;
        weight += receipt.weight();
        sequence++;
    }

    /** The writer is private to an active validation. An interrupted,
     * invalid or unaffordable copy is never visible to a borrower. */
    final class Writer implements AutoCloseable {
        private final PlanningBudget budget;
        private final List<String> excluded = new ArrayList<>();
        private final List<Term<K>> terms = new ArrayList<>();
        private long reserved, retained;
        private boolean closed;

        Writer(PlanningBudget budget) {
            this.budget = budget;
        }

        private boolean append(long workspace, long size) {
            if (closed) return false;
            if (reserved == 0) {
                workspace += 256;
                size += 256;
            }
            if (size > LIMIT - retained || !budget.tryCacheScan(1) || !budget.tryReserveSpare(workspace)) {
                close();
                return false;
            }
            reserved += workspace;
            retained += size;
            return true;
        }

        boolean closed() { return closed; }

        void exclude(String name) {
            if (append(16, 32L + 2L * name.length())) excluded.add(name);
        }

        void add(K key, BigInteger price, BigInteger opening, BigInteger goal) {
            if (closed) return;
            // The price and key are already live in the proof. The transient
            // builder allocates a record, list storage and possibly lifted
            // inventory amounts. After handoff charge all retained integers.
            long lifted = liftedBytes(opening) + liftedBytes(goal);
            long bits = (long) price.bitLength() + opening.bitLength() + goal.bitLength();
            if (append(64 + lifted, 256 + (bits + 7) / 8)) terms.add(new Term<>(key, price, opening, goal));
        }

        private long liftedBytes(BigInteger amount) {
            return amount.signum() == 0 ? 0 : 64L + (amount.bitLength() + 7L) / 8;
        }

        void publish() {
            try {
                if (!closed && !terms.isEmpty()) {
                    PlanRetention.optional(budget, "quantity_cache", () -> {
                        if (budget.tryCacheScan(1)) retain(new Receipt<>(excluded, terms, retained));
                    });
                }
            } finally { close(); }
        }

        @Override public void close() {
            if (!closed) {
                budget.release(reserved);
                reserved = 0;
                closed = true;
            }
        }
    }

    Writer writer(PlanningBudget budget) {
        return budget.remainingCachePreparationTicks() == 0 ? null : new Writer(budget);
    }

    private synchronized void counted(boolean hit) {
        if (hit) hits++;
        else misses++;
    }

    private synchronized Map.Entry<Long, Receipt<K>> previous(long before) {
        return receipts.lowerEntry(before);
    }

    enum Match { CONTINUE, COVERED, PRICES, MISS }

    /** Each comparison is auxiliary service. Neither user keys nor stock
     * readers run under the table lock. Writes during a suspension cannot
     * restart the scan, extend its finite horizon or mutate a pinned entry. */
    final class Lookup {
        private final PlanningBudget budget;
        private final Set<String> excluded;
        private final Set<K> external;
        private final Function<K, BigInteger> stock, goal;
        private long before = Long.MAX_VALUE, priceTicks;
        private Receipt<K> receipt;
        private int row, scope;
        private boolean covered, relevant, stockSensitive;
        private Match result = Match.CONTINUE;

        Lookup(Set<String> excluded, Set<K> external, Function<K, BigInteger> stock,
               Function<K, BigInteger> goal, PlanningBudget budget) {
            this.excluded = excluded;
            this.external = external;
            this.stock = stock;
            this.goal = goal;
            this.budget = budget;
        }

        Match step() { return step(true); }

        // In a DFS the original production and seed obligations are fixed.
        // Only the marking changes. An inapplicable goal can never become a
        // covered receipt deeper in this prefix, irrespective of its prices.
        Match coverage() { return step(false); }
        boolean stockSensitive() { return stockSensitive; }

        private Match step(boolean prices) {
            // Only the complete domain has a reusable port index.
            prices &= excluded.isEmpty();
            if (result != Match.CONTINUE) return result;
            try {
                do {
                    budget.cacheScan();
                    if (receipt == null) {
                        var entry = previous(before);
                        if (entry == null) return finish(false);
                        before = entry.getKey();
                        receipt = entry.getValue();
                        row = scope = 0;
                        priceTicks = 0;
                        covered = true;
                        relevant = false;
                        if (excluded.size() < receipt.excluded.size()) receipt = null;
                    } else if (scope < receipt.excluded.size()) {
                        // A stronger exclusion is safe. Opening even one new
                        // source outside the proof domain invalidates it.
                        if (!excluded.contains(receipt.excluded.get(scope++))) receipt = null;
                    } else {
                        var term = receipt.terms.get(row++);
                        if (external.contains(term.key)) {
                            receipt = null;
                            continue;
                        }
                        var needed = goal.apply(term.key);
                        relevant |= needed.signum() > 0;
                        if (needed.compareTo(term.goal) < 0) {
                            if (!prices) {
                                receipt = null;
                                continue;
                            }
                            covered = false;
                        }
                        if (covered || prices) {
                            var opening = stock.apply(term.key);
                            if (covered && opening.compareTo(term.opening) > 0) covered = false;
                            if (prices) priceTicks += ResourceBalance.cost(term.price, needed, opening);
                        }
                        if (row == receipt.terms.size()) {
                            if (covered) return finish(true);
                            if (relevant && prices) return result = Match.PRICES;
                            stockSensitive |= relevant;
                            receipt = null;
                        }
                    }
                } while (budget.continueTurn());
                return Match.CONTINUE;
            } catch (RuntimeException failure) {
                budget.failedLookup("quantity_certificate", failure);
                return finish(false);
            }
        }

        ResourceBalance<K> takePrices() {
            if (result != Match.PRICES) throw new IllegalStateException("no matching price system");
            var terms = receipt.terms;
            result = Match.CONTINUE;
            receipt = null;
            return new ResourceBalance<>(terms, stock, goal, budget, priceTicks, QuantityReceipts.this);
        }

        private Match finish(boolean hit) {
            counted(hit);
            receipt = null;
            return result = hit ? Match.COVERED : Match.MISS;
        }
    }
}
