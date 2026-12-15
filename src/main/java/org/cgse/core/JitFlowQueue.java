// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.TreeSet;

/** One entry per runnable stage. Freeze each hint on insertion so a receipt cannot
 * mutate a tree key. Alternate longest downstream path with the oldest runnable stage. */
final class JitFlowQueue {
    private record Entry(int node, long priority, long sequence) {}
    private final LinkedHashMap<Integer, Entry> fifo = new LinkedHashMap<>();
    private final TreeSet<Entry> ranked = new TreeSet<>(Comparator.comparingLong(Entry::priority).reversed()
            .thenComparingLong(Entry::sequence).thenComparingInt(Entry::node));
    private long sequence;
    private boolean preferFifo;

    boolean isEmpty() { return fifo.isEmpty(); }

    void add(int node, long priority) {
        var entry = new Entry(node, priority, sequence++);
        if (fifo.putIfAbsent(node, entry) == null) ranked.add(entry);
    }

    int poll(boolean intelligent) {
        var oldest = fifo.values().iterator().next();
        var selected = intelligent && !preferFifo ? ranked.first() : oldest;
        preferFifo = selected != oldest;
        fifo.remove(selected.node);
        ranked.remove(selected);
        return selected.node;
    }
}
