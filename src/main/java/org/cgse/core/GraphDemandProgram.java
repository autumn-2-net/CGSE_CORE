// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Immutable ordinary-region instructions. Counts, remainders and stock remain request-local. */
final class GraphDemandProgram<K> {
    /** Inputs precede outputs. Lists are private to the builder until publication. */
    record Ports<K>(List<K> keys, List<BigInteger> amounts, int inputs) {}

    static final long MAX_BYTES = 4L << 20;
    final List<GraphCompiler.Region<K>> topology;
    final long weight, bytes;
    private final List<Ports<K>> regions;

    private GraphDemandProgram(Preparation<K> prepared) {
        topology = prepared.topology;
        regions = prepared.ports;
        weight = prepared.weight;
        bytes = prepared.bytes;
    }

    Ports<K> region(int id) { return regions.get(id); }

    /**
     * A compiler leases the cursor to one request at a time. Only immutable recipe
     * data crosses orders. A quota refusal keeps the next unread port, including
     * inside a single large region. No request budget, stock or demand is stored.
     */
    static final class Preparation<K> {
        private final List<GraphCompiler.Region<K>> topology;
        private final List<Ports<K>> ports = new ArrayList<>();
        private Iterator<Map.Entry<K, Long>> cursor;
        private Ports<K> active;
        private boolean outputs;
        private int ordinary;
        long weight;
        volatile long bytes = 256; // observable while leased, without reading the writer's lists
        boolean unsupported;

        Preparation(List<GraphCompiler.Region<K>> topology) {
            this.topology = topology;
        }

        boolean started() { return weight > 0; }
        boolean owns(List<GraphCompiler.Region<K>> regions) { return topology == regions; }

        GraphDemandProgram<K> resume(PlanningBudget budget) {
            // The lease was admitted before the lookup. Complete one paid
            // transition even if that lookup used the tail of a short visit.
            boolean first = true;
            while (ports.size() < topology.size()) {
                if (active == null) {
                    if ((!first && budget.yieldRequested()) || !budget.tryCacheScan(1)) return null;
                    first = false;
                    bytes += 32;
                    weight++;
                    var region = topology.get(ports.size());
                    if (region.cyclic() || region.recipes().size() != 1 || region.recipes().get(0).hasInputReturns()) {
                        ports.add(null);
                        continue;
                    }
                    var recipe = region.recipes().get(0);
                    int inputs = recipe.inputs().size(), produced = recipe.outputs().size();
                    long entries = inputs + (long) produced;
                    long needed = 128L + 192L * entries;
                    // Keep the full structural bound, but grow storage and
                    // eviction weight only as the owner pays for each port.
                    int remaining = topology.size() - ports.size() - 1;
                    if (needed > MAX_BYTES - bytes - 32L * remaining || weight + entries + remaining > 32768) {
                        unsupported = true;
                        return null;
                    }
                    bytes += 128;
                    active = new Ports<>(new ArrayList<>(), new ArrayList<>(), inputs);
                    cursor = recipe.inputs().entrySet().iterator();
                    outputs = false;
                }
                var keys = active.keys();
                var amounts = active.amounts();
                while (cursor.hasNext()) {
                    // Charge the key and the exact amount before advancing the cursor.
                    if ((!first && budget.yieldRequested()) || !budget.tryCacheScan(2)) return null;
                    first = false;
                    var entry = cursor.next();
                    long amount = entry.getValue();
                    amounts.add(amount == 1 ? BigInteger.ONE : BigInteger.valueOf(amount));
                    keys.add(entry.getKey());
                    bytes += amount == 1 ? 128 : 192;
                    weight++;
                }
                if (!outputs) {
                    outputs = true;
                    cursor = topology.get(ports.size()).recipes().get(0).outputs().entrySet().iterator();
                } else {
                    ordinary++;
                    ports.add(active);
                    active = null;
                    cursor = null;
                }
            }
            budget.checkpoint();
            unsupported = ordinary == 0;
            return unsupported ? null : new GraphDemandProgram<>(this);
        }
    }
}
