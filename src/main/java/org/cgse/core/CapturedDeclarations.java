// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reject stale captured providers before funding or decoding any ordinal.
 * A matching declaration is only a precondition for paid replay. No variant
 * is selected and no combination arithmetic is performed here.
 */
final class CapturedDeclarations {
    private final List<? extends CapturedCatalog.Entry<?>> previous;
    private Map<String, CapturedRecipe<?>> moved;
    private CapturedRecipe<?> left, right;
    private int cursor, input, candidate, output;
    private long memory;

    CapturedDeclarations(List<? extends CapturedCatalog.Entry<?>> previous) {
        this.previous = previous;
    }

    /** Provider indices are a hint. A reordered catalog may still match by
     * name. Collect those selected rows for a single scan of the old list. */
    boolean select(int index, CapturedCatalog.Entry<?> row, PlanningBudget budget) {
        if (index < previous.size() && previous.get(index).id().equals(row.id())) {
            compare(previous.get(index).recipe(), row.recipe());
        } else {
            if (moved != null && moved.containsKey(row.id())) return true;
            if (!budget.tryReserveSpare(128)) return false;
            memory += 128;
            if (moved == null) moved = new HashMap<>();
            moved.put(row.id(), row.recipe());
        }
        return true;
    }

    void release(PlanningBudget budget) {
        if (memory != 0) budget.release(memory);
        memory = 0;
        moved = null;
    }

    private void compare(CapturedRecipe<?> before, CapturedRecipe<?> after) {
        if (before == after) return;
        left = before;
        right = after;
        input = output = 0;
        candidate = -1;
    }

    boolean pending() { return left != null; }
    boolean reordered() { return moved != null && !moved.isEmpty(); }

    /** One lookup visit per old row, input, candidate or output. */
    boolean step() {
        if (left == null) {
            if (cursor == previous.size()) return false;
            var old = previous.get(cursor++);
            var current = moved.remove(old.id());
            if (current != null) compare(old.recipe(), current);
            return true;
        }
        if (left.external() != right.external() || left.captureBounded() != right.captureBounded() ||
                left.inputs().size() != right.inputs().size() || left.outputs().size() != right.outputs().size())
            return false;
        if (input < left.inputs().size()) {
            var a = left.inputs().get(input);
            var b = right.inputs().get(input);
            if (candidate < 0) {
                if (a.multiplier() != b.multiplier() || a.mode() != b.mode() ||
                        a.candidates().size() != b.candidates().size()) return false;
                candidate = 0;
            } else {
                if (!a.candidates().get(candidate).equals(b.candidates().get(candidate))) return false;
                candidate++;
            }
            if (candidate == a.candidates().size()) {
                input++;
                candidate = -1;
            }
        } else if (output < left.outputs().size()) {
            if (!left.outputs().get(output).equals(right.outputs().get(output))) return false;
            output++;
        } else left = right = null;
        return true;
    }
}
