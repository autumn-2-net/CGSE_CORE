// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.Iterator;
import java.util.List;
import java.util.Map;

/**
 * Positive-only substitution A^m B^n. Fold one material of the physical
 * word at a time. Each column uses the same endpoint arithmetic as replay.
 * Failure here discards a projection, never a feasible physical count.
 */
final class CountMacroLink<K> {
    private final GraphRecipe<K> first, last;
    private final List<Map<K, Long>> ports;
    private final GraphRecipe.Assembly<K> row = GraphRecipe.Assembly.byMaterial();
    private final String id;
    final long starts, finishes;
    private int port;
    private Iterator<K> keys;
    private GraphRecipe<K> product;
    private boolean done;

    CountMacroLink(GraphRecipe<K> first, GraphRecipe<K> last, K seam, String id) {
        this.first = first;
        this.last = last;
        this.id = id;
        long made = first.outputs().get(seam), used = last.inputs().get(seam);
        long gcd = BigInteger.valueOf(made).gcd(BigInteger.valueOf(used)).longValueExact();
        starts = used / gcd;
        finishes = made / gcd;
        ports = List.of(first.inputs(), first.outputs(), last.inputs(), last.outputs());
        keys = ports.get(0).keySet().iterator();
    }

    private boolean seen(K key) {
        for (int p = 0; p < port; p++) if (ports.get(p).containsKey(key)) return true;
        return false;
    }

    boolean step(PlanningBudget budget) {
        if (done) return true;
        do {
            while (!keys.hasNext()) {
                if (++port == ports.size()) {
                    if (row.hasOutput()) product = row.finish(id, id);
                    return done = true;
                }
                keys = ports.get(port).keySet().iterator();
            }
            K key = keys.next();
            if (seen(key)) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                continue;
            }
            budget.charge(1);
            var column = new SequenceSummary.Row();
            column.batch(first.inputs().getOrDefault(key, 0L), first.outputs().getOrDefault(key, 0L), starts);
            column.batch(last.inputs().getOrDefault(key, 0L), last.outputs().getOrDefault(key, 0L), finishes);
            if (!column.emit(row, key)) return done = true;
        } while (budget.continueTurn());
        return false;
    }

    GraphRecipe<K> product() { return product; }
}
