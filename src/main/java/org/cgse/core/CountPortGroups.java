// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

/** Intern immutable material rows, with a resumable exact check even on hash collisions. */
final class CountPortGroups<K> {
    private record Group<K>(Map<K, Long> sample, int id, Group<K> previous) {}

    private final Map<CountPortKey, Group<K>> rows = new HashMap<>();
    private int groups;
    private Map<K, Long> active;
    private CountPortKey key;
    private Group<K> peer;
    private Iterator<Map.Entry<K, Long>> scan;
    private int sum;

    /** Positive IDs are local to this index. Zero leaves this input pending. */
    int label(Map<K, Long> ports, PlanningBudget budget) {
        if (active == null) {
            active = ports;
            sum = 0;
            scan = ports.entrySet().iterator();
        } else if (active != ports) throw new IllegalStateException("Changed input during comparison");
        do {
            if (key == null) {
                if (ports.size() <= 1) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    key = CountPortKey.of(ports);
                } else {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    sum += scan.next().hashCode();
                    if (scan.hasNext()) continue;
                    key = new CountPortKey(ports.size(), sum);
                }
                peer = rows.get(key);
                scan = null;
            }
            if (peer == null) {
                rows.put(key, new Group<>(ports, ++groups, rows.get(key)));
                return finish(groups);
            }
            if (ports == peer.sample() || ports.isEmpty()) return finish(peer.id());
            if (scan == null) scan = ports.entrySet().iterator();
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            var entry = scan.next();
            if (!entry.getValue().equals(peer.sample().get(entry.getKey()))) {
                peer = peer.previous();
                scan = null;
            } else if (!scan.hasNext()) return finish(peer.id());
        } while (budget.continueTurn());
        return 0;
    }

    private int finish(int id) {
        active = null;
        key = null;
        peer = null;
        scan = null;
        return id;
    }
}
