// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.lang.ref.WeakReference;
import java.math.BigInteger;
import java.util.Iterator;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

/** A compatible handle may propose a replay. Only the same verified
 * execution under an identical immutable order can skip that replay. */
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

    /** The caller's handle owns one existing frozen inventory snapshot.
     * A handle must not keep a replaced compiler or its caches resident. */
    record Verified<K>(WeakReference<Object> source, Map<K, Long> stock, BigInteger targetStock,
                       boolean expandAllocations) {}

    static final class Match<K> {
        private final PlanReuseScope<K> prior;
        private final Verified<K> verified;
        private Iterator<K> external, seeds, inventory;
        private Iterator<Map.Entry<K, BigInteger>> initial;
        private CapturedDeclarations declarations;
        private boolean accepted, exact;

        Match(PlanReuseScope<K> prior, Verified<K> verified) {
            this.prior = prior;
            this.verified = verified;
        }

        boolean compatible(PlanReuseScope<K> current) { return prior.compatible(current); }
        boolean accepted() { return accepted; }
        boolean exact() { return exact; }
        CapturedDeclarations declarations() { return declarations; }

        private static boolean same(BigInteger before, BigInteger after) {
            return before.getClass() == BigInteger.class && after.getClass() == BigInteger.class && before.equals(after);
        }

        /** Compare ordinary transfer views directly. Only a saturated value
         * can conceal differences in the exact captured stock. */
        private boolean sameStock(Map<K, Long> stock, PlanningBudget budget) {
            int limit = budget.cacheScanBatch(16);
            int visits = 0;
            try {
                do {
                    visits++;
                    K key = inventory.next();
                    Long priorAmount = verified.stock.get(key);
                    if (!priorAmount.equals(stock.get(key)) || priorAmount == Long.MAX_VALUE &&
                            !same(PlanningInventory.exactAmount(verified.stock, key),
                                    PlanningInventory.exactAmount(stock, key))) return false;
                } while (visits < limit && inventory.hasNext());
                return true;
            } finally {
                budget.recordCacheScans(visits);
            }
        }

        boolean step(PlanReuseScope<K> current, Object source, Map<K, Long> stock, BigInteger targetStock,
                     boolean expandAllocations, GraphPlan<K> plan, PlanningBudget budget) {
            try {
                do {
                    if (external == null) {
                        budget.cacheScan();
                        if (!Objects.equals(RecipeContract.indexKey(prior.target), current.target)) return true;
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
                    } else if (!accepted) {
                        // Different inventory or catalog still permits a paid
                        // replay, never transfer of the old verification.
                        accepted = true;
                        if (verified == null || !budget.algorithmEnabled(PlanReuseVerification.ID)) return true;
                        budget.cacheScan();
                        Object owner = verified.source.get();
                        if (owner != source) {
                            if (source instanceof CapturedCatalog<?>) {
                                if (owner instanceof CapturedCatalog<?> old) declarations = old.declarations();
                                else if (owner == null) accepted = false;
                            }
                            return true;
                        }
                        if (verified.expandAllocations != expandAllocations ||
                                verified.stock.size() != stock.size() || !same(verified.targetStock, targetStock)) return true;
                        if (verified.stock != stock || PlanningInventory.hasWideAmounts(stock))
                            inventory = verified.stock.keySet().iterator();
                        initial = plan.initialExact().entrySet().iterator();
                    } else if (inventory != null && inventory.hasNext()) {
                        if (!sameStock(stock, budget)) return true;
                    } else if (initial.hasNext()) {
                        // A paid proposal can carry a caller-supplied Number.
                        // Never attest a mutable BigInteger subclass.
                        budget.cacheScan();
                        var input = initial.next();
                        RecipeContract.indexKey(input.getKey());
                        if (input.getValue().getClass() != BigInteger.class) return true;
                    } else {
                        exact = true;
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
