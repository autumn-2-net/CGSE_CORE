// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Iterator;
import java.util.Map;

/** Exact machine contract after the caller has selected a physical provider.
 * Source IDs and binding names are checked separately to permit explicit rebinds. */
final class RecipeContract<K> {
    enum Result { MORE, MATCH, DIFFERENT, STALE }
    private enum Charge { LOOKUP, VERIFY, COMPILE }

    private final GraphRecipe<K> previous, current;
    private int slot;
    private Iterator<Map.Entry<K, Long>> outputs;
    private long ticks;

    RecipeContract(GraphRecipe<K> previous, GraphRecipe<K> current) {
        this.previous = previous;
        this.current = current;
    }

    GraphRecipe<K> current() { return current; }

    // Singleton collections and ordered slots can compare equal without
    // hashing a retained key. A balance map or an execution index will hash
    // it later. Check that boundary while only the old proposal is at stake.
    static <K> K indexKey(K key) {
        key.hashCode();
        return key;
    }

    // One provider admission normally fits in a single check. Once the
    // comparison itself exceeds that service, let ordinary search compete.
    boolean expanded() { return ticks > PlanningBudget.WORK_SCALE; }

    Result step(PlanningBudget budget, boolean compilation) {
        return step(budget, compilation ? Charge.COMPILE : Charge.VERIFY);
    }

    /** Compare two already frozen bindings. No decoding, rebinding,
     * inventory check or physical word validation occurs here. */
    Result match(PlanningBudget budget) {
        return step(budget, Charge.LOOKUP);
    }

    private Result step(PlanningBudget budget, Charge charge) {
        do {
            ticks += switch (charge) {
                case LOOKUP -> budget.cacheScan();
                case COMPILE -> budget.compilationScan();
                case VERIFY -> budget.operation(PlanningBudget.Operation.SCAN, 0);
            };
            if (previous.slots().size() != current.slots().size() ||
                    previous.outputs().size() != current.outputs().size()) return Result.DIFFERENT;
            try {
                if (slot < previous.slots().size()) {
                    var before = previous.slots().get(slot);
                    var after = current.slots().get(slot);
                    if (!before.equals(after)) return Result.DIFFERENT;
                    if (before.key() != after.key()) indexKey(before.key());
                    slot++;
                } else {
                    // Outputs are unordered. This includes configuration returns
                    // even when they are absent from the physical output index.
                    if (outputs == null) outputs = previous.outputs().entrySet().iterator();
                    var port = outputs.next();
                    var key = current.outputs().size() == 1 ? indexKey(port.getKey()) : port.getKey();
                    if (!port.getValue().equals(current.outputs().get(key))) return Result.DIFFERENT;
                    if (!outputs.hasNext()) return Result.MATCH;
                }
            } catch (RuntimeException failure) {
                budget.failedLookup("plan_reuse", failure);
                return Result.STALE;
            }
        } while (budget.continueTurn());
        return Result.MORE;
    }
}
