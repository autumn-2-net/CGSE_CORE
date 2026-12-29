// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.Map;
import java.util.function.Predicate;

/** Compares completed bills within one request; no search state or inventory is cached. */
final class RefillPreviewSelection<K> extends RefillComparison<K> {
    private final GraphPlan<K> retained, proposed;
    private boolean less, more, retainedTerminal = true, proposedTerminal = true;
    private GraphPlan<K> result;
    private final Predicate<K> sources;
    private final Map<K, Long> stock;
    private final GraphCompiler<K> compiler;
    private boolean growing;
    private int oldIntermediate, newIntermediate, oldCarry, newCarry;
    private int oldProduced, newProduced, oldAbsent, newAbsent;
    private boolean largerOpening, smallerOpening;
    private boolean higherDraw, lowerDraw;
    private final Share held = new Share(), replacement = new Share();

    /** A dimensionless tie break between stocked cycle forms. A change of
     * unit (for example, buckets to millibuckets) cannot change this order. */
    private static final class Share {
        private BigInteger need = BigInteger.ZERO, opening = BigInteger.ONE;

        void observe(BigInteger gap, BigInteger stock) {
            if (gap.multiply(opening).compareTo(need.multiply(stock)) > 0) {
                need = gap;
                opening = stock;
            }
        }

        boolean smallerThan(Share other) {
            return need.multiply(other.opening).compareTo(other.need.multiply(opening)) < 0;
        }
    }

    RefillPreviewSelection(GraphPlan<K> retained, GraphPlan<K> proposed, PlanningBudget budget) {
        this(retained, proposed, budget, null, Map.of(), null);
    }

    RefillPreviewSelection(GraphPlan<K> retained, GraphPlan<K> proposed, PlanningBudget budget,
                           Predicate<K> sources, Map<K, Long> stock, GraphCompiler<K> compiler) {
        super(proposed, retained, budget);
        this.compiler = compiler;
        this.sources = sources;
        this.stock = stock;
        this.retained = retained; this.proposed = proposed;
    }

    @Override void observe(K key, BigInteger value, boolean reverse, int comparison) {
        var plan = reverse ? retained : proposed;
        boolean terminal = plan.missingBoundary(key).source() ==
                GraphPlan.MissingSource.TERMINAL_UNDER_CURRENT_COVERAGE;
        if (sources != null && sources.test(key)) {
            largerOpening |= comparison > 0;
            smallerOpening |= comparison < 0;
            var opening = PlanningInventory.exactAmount(stock, key);
            var producers = compiler.producers(key);
            if (producers.size() == 1) {
                var r = producers.get(0);
                growing |= r.inputs().containsKey(key);
                if (r.outputs().size() > 1) {
                    if (reverse) oldCarry++; else newCarry++;
                }
                if (r.inputs().size() == 1 && r.outputs().size() == 1 &&
                        r.outputs().get(key).equals(r.inputs().values().iterator().next())) {
                    if (reverse) oldIntermediate++; else newIntermediate++;
                }
            }
            if (reverse) oldProduced++;
            else newProduced++;
            if (opening.signum() == 0) {
                if (reverse) oldAbsent++;
                else newAbsent++;
            } else (reverse ? held : replacement).observe(value, opening);
        } else if (sources != null && comparison != 0) {
            var available = PlanningInventory.exactAmount(stock, key);
            if (available.signum() > 0) {
                // Giving up a feed entirely can make a bill shorter
                // merely by buying the product of that feed instead.
                var smaller = comparison > 0 ? retained : proposed;
                if (smaller.initialExact().getOrDefault(key, BigInteger.ZERO).signum() > 0) {
                    higherDraw |= comparison > 0;
                    lowerDraw |= comparison < 0;
                }
            }
        }
        if (reverse) retainedTerminal &= terminal;
        else proposedTerminal &= terminal;
        less |= comparison < 0;
        more |= comparison > 0;
    }

    boolean step() {
        if (result != null) return true;
        if (!advance()) return false;
        // An exact per-key improvement wins even if available stock
        // changes which source boundary is visible. Incomparable bills
        // retain the existing terminal and catalyst policy priorities.
        if (less != more) result = less ? proposed : retained;
        // A price recommendation never eliminates a witness. Prefer raw
        // inputs and existing inventory. Between equivalent openings,
        // avoid buying an internal one-for-one conversion in preference
        // to a carrier supplied with the output. A self-replenishing
        // ingredient can replace multiple purchases.
        else if (oldProduced != newProduced)
            result = oldProduced < newProduced ? retained : proposed;
        else if (oldAbsent != newAbsent)
            result = oldAbsent < newAbsent ? retained : proposed;
        else if (oldCarry != newCarry)
            result = oldCarry > newCarry ? retained : proposed;
        else if (oldIntermediate != newIntermediate)
            result = oldIntermediate < newIntermediate ? retained : proposed;
        else if (!growing && oldProduced > 0 && retained.missingExact().size() != proposed.missingExact().size())
            result = retained.missingExact().size() < proposed.missingExact().size() ? retained : proposed;
        else if (oldProduced > 0 && higherDraw != lowerDraw)
            result = lowerDraw ? proposed : retained;
        else if (smallerOpening != largerOpening)
            result = smallerOpening ? proposed : retained;
        else if (sources != null && oldAbsent == 0 && (held.smallerThan(replacement) || replacement.smallerThan(held)))
            result = held.smallerThan(replacement) ? retained : proposed;
        else if (sources != null && !less && !more && proposed.recipes().size() < retained.recipes().size())
            result = proposed;
        else if (sources != null) result = retained;
        else result = retainedTerminal && !proposedTerminal ? retained : proposed;
        return true;
    }

    GraphPlan<K> result() { return result; }
}
