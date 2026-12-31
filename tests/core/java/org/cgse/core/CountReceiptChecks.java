// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.List;

/** Explicitly run every changed rule for the independent proof oracles.
 * A live count search instead schedules these steps only for its competing branches. */
final class CountReceiptChecks {
    private CountReceiptChecks() {}

    static List<CountRowTemplates.Consequence> replay(CountRowTemplates cache, RecipeCountModel<?> model,
                                                     PlanningBudget budget) {
        var pending = new ArrayList<CountRowTemplates.Replay>();
        var result = new ArrayList<>(cache.reuse(model, budget, pending::add));
        for (var rule : pending) {
            var cut = rule.derive(budget);
            if (cut != null) result.add(cut);
        }
        return List.copyOf(result);
    }

    static List<CountConflict> replay(CountSessions cache, RecipeCountModel<?> model, PlanningBudget budget) {
        var pending = new ArrayList<CountSessions.Replay>();
        var result = new ArrayList<>(cache.reuse(model, budget, pending::add));
        for (var rule : pending) result.addAll(rule.derive(budget));
        return List.copyOf(result);
    }
}
