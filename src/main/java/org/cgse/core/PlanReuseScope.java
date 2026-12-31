// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** The scope of a host's reuse handle. Matching is not a physical receipt.
 * Stock, physical bindings and dispatch obligations still belong to replay. */
record PlanReuseScope<K>(K target, long amount, boolean preserve, boolean craftLess, String strategy,
                         CatalystPolicy catalysts, boolean forceCraft, boolean replanning,
                         boolean fallbackEnabled, boolean boundedAlternatives, GraphMode firstMode,
                         Set<K> external, Map<K, Long> requiredSeeds) {

    /** Configuration is allowed to change until submission. No clock, cancellation
     * callback or user-key traversal belongs in a configuration setter. */
    boolean compatible(PlanReuseScope<?> other) {
        return amount == other.amount && preserve == other.preserve && craftLess == other.craftLess &&
                Objects.equals(strategy, other.strategy) && Objects.equals(catalysts, other.catalysts) &&
                forceCraft == other.forceCraft && replanning == other.replanning &&
                fallbackEnabled == other.fallbackEnabled && boundedAlternatives == other.boundedAlternatives &&
                firstMode == other.firstMode && external.size() == other.external.size() &&
                requiredSeeds.size() == other.requiredSeeds.size();
    }

    static final class Match<K> {
        private final PlanReuseScope<K> prior;
        private Iterator<K> external, seeds;
        private boolean accepted;

        Match(PlanReuseScope<K> prior) { this.prior = prior; }

        boolean compatible(PlanReuseScope<K> current) { return prior.compatible(current); }
        boolean accepted() { return accepted; }

        boolean step(PlanReuseScope<K> current, PlanningBudget budget) {
            try {
                do {
                    if (external == null) {
                        budget.cacheScan();
                        if (!Objects.equals(prior.target, current.target)) return true;
                        external = prior.external.iterator();
                        seeds = prior.requiredSeeds.keySet().iterator();
                    } else if (external.hasNext()) {
                        budget.cacheScan();
                        if (!current.external.contains(external.next())) return true;
                    } else if (seeds.hasNext()) {
                        budget.cacheScan();
                        K key = seeds.next();
                        if (!PlanningInventory.exactAmount(current.requiredSeeds, key)
                                .equals(PlanningInventory.exactAmount(prior.requiredSeeds, key))) return true;
                    } else {
                        accepted = true;
                        return true;
                    }
                } while (budget.continueTurn());
                return false;
            } catch (RuntimeException failure) {
                budget.failedLookup("plan_reuse", failure);
                return true;
            }
        }
    }
}
