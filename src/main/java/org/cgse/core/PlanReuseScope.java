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

    /** A prior word can only be considered under a stock key covering its
     * recorded, non-external inputs. Passing this filter never funds a plan. */
    static final class Inputs<K> {
        private final Iterator<Map.Entry<K, BigInteger>> entries;

        Inputs(GraphPlan<K> plan) { entries = plan.initialExact().entrySet().iterator(); }

        boolean hasNext() { return entries.hasNext(); }

        boolean immutable() {
            var input = entries.next();
            RecipeContract.indexKey(input.getKey());
            return input.getValue().getClass() == BigInteger.class;
        }

        boolean matches(Map<K, Long> stock, Set<K> external) {
            var input = entries.next();
            K key = input.getKey();
            return external.contains(key) || input.getValue().compareTo(PlanningInventory.exactAmount(stock, key)) <= 0;
        }
    }

    static final class Match<K> {
        private final PlanReuseScope<K> prior;
        private final Verified<K> verified;
        private Iterator<K> external, seeds, inventory;
        private Inputs<K> initial;
        private PlanVerification.DeliveryMinimum delivery;
        private CapturedDeclarations declarations;
        private boolean accepted, identical, exact;
        private String rejection = "request_configuration";

        Match(PlanReuseScope<K> prior, Verified<K> verified) {
            this.prior = prior;
            this.verified = verified;
        }

        boolean compatible(PlanReuseScope<K> current) { return prior.compatible(current); }
        boolean accepted() { return accepted; }
        boolean exact() { return exact; }
        String rejection() { return rejection; }
        CapturedDeclarations declarations() { return accepted ? declarations : null; }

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
                        if (!PlanningInventory.matchesEntry(prior.requiredSeeds, current.requiredSeeds, key)) return true;
                    } else if (!accepted) {
                        accepted = true;
                        if (!budget.algorithmEnabled(PlanReuseVerification.ID)) return true;
                        budget.cacheScan();
                        // Every handle without transferable verification must
                        // still pass the stock and replay cost checks. An owned
                        // replan suffix is constructed separately, after matching.
                        initial = new Inputs<>(plan);
                        if (verified == null || !plan.status().executable()) continue;
                        Object owner = verified.source.get();
                        if (owner != source) {
                            if (source instanceof CapturedCatalog<?>) {
                                if (owner instanceof CapturedCatalog<?> old) declarations = old.declarations();
                                else if (owner == null) {
                                    accepted = false;
                                    rejection = "expired_source";
                                    return true;
                                }
                            }
                            continue;
                        }
                        identical = verified.expandAllocations == expandAllocations &&
                                verified.stock.size() == stock.size() && PlanningInventory.sameExact(verified.targetStock, targetStock);
                        if (identical && (verified.stock != stock || PlanningInventory.hasWideAmounts(stock)))
                            inventory = verified.stock.keySet().iterator();
                    } else if (inventory != null && inventory.hasNext()) {
                        if (!PlanningInventory.matchesBatch(verified.stock, stock, inventory, budget)) {
                            identical = false;
                            inventory = null;
                        }
                    } else if (initial.hasNext()) {
                        budget.cacheScan();
                        if (identical) {
                            // Never attest a caller-supplied BigInteger subclass.
                            if (!initial.immutable()) return true;
                        } else if (!initial.matches(stock, current.external)) {
                            accepted = false;
                            rejection = "stock";
                            return true;
                        }
                    } else if (identical) {
                        exact = true;
                        return true;
                    } else {
                        if (delivery == null) delivery = new PlanVerification.DeliveryMinimum(plan);
                        long room = budget.remainingWork();
                        if (room >= PlanReuseVerification.minimumWork(plan, current.requiredSeeds, delivery) &&
                                !delivery.step(budget)) continue;
                        if (room < PlanReuseVerification.minimumWork(plan, current.requiredSeeds, delivery)) {
                            accepted = false;
                            rejection = "replay_budget";
                        }
                        return true;
                    }
                } while (budget.continueTurn());
                return false;
            } catch (RuntimeException failure) {
                budget.failedLookup("plan_reuse", failure);
                accepted = false;
                rejection = "stale_key";
                return true;
            }
        }
    }
}
