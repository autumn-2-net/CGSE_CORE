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
    private int oldCarry, newCarry;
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

    // A settled archive can change the displayed terminal bill without
    // steering a subsequent search. Incomparable currencies have no
    // exchange rate. Prefer fewer restocks, fewer absent materials and
    // then the smallest worst fractional top-up. Equal scores keep the
    // incumbent. No scores, proofs or states are shared across orders.
    static final class Display<K> {
        private final GraphPlan<K> original;
        private final Predicate<K> producer;
        private final CapturedBounds.Floor<K> floor;
        private BigInteger due;
        private final Map<K, Long> stock;
        private final PlanningBudget budget;
        private GraphPlan<K> member, selected;
        private int index = -1, best = -1, absent, bestAbsent;
        private Share fraction, bestFraction;
        private java.util.Iterator<Map.Entry<K, BigInteger>> remaining;

        Display(GraphPlan<K> plan, GraphCompiler<K> compiler, Map<K, Long> stock, PlanningBudget budget) {
            this(plan, compiler::hasRegisteredProducer, stock, budget, null);
        }

        Display(GraphPlan<K> plan, Predicate<K> producer, Map<K, Long> stock, PlanningBudget budget,
                CapturedBounds.Floor<K> floor) {
            this.floor = floor;
            original = selected = plan;
            this.producer = producer;
            this.stock = stock;
            this.budget = budget;
        }

        boolean step() {
            do {
                if (index == original.alternatives().size()) return true;
                budget.dispatch();
                if (remaining == null) {
                    member = index < 0 ? original : original.alternatives().get(index);
                    if (index >= 0 && !comparable(member)) {
                        index++;
                        continue;
                    }
                    remaining = member.missingExact().entrySet().iterator();
                    if (floor != null) due = floor.lower();
                    fraction = new Share();
                    absent = 0;
                }
                var value = remaining.next();
                if (producer.test(value.getKey())) {
                    if (index < 0) return true;
                } else {
                    if (floor != null) {
                        budget.check();
                        var cost = floor.debit(value.getKey(), value.getValue());
                        if (cost == null || cost.compareTo(due) > 0) {
                            if (index < 0) return true;
                            remaining = null;
                            index++;
                            continue;
                        }
                        due = due.subtract(cost);
                    }
                    var have = PlanningInventory.exactAmount(stock, value.getKey());
                    if (have.signum() == 0) absent++;
                    else fraction.observe(value.getValue(), have);
                    if (remaining.hasNext()) continue;
                    if (floor != null && due.signum() != 0) throw new PlanChannel.Conflict();
                    if (index < 0 || member.missingExact().size() < selected.missingExact().size() ||
                            absent < bestAbsent || absent == bestAbsent && absent == 0 &&
                                    fraction.smallerThan(bestFraction)) {
                        best = index;
                        bestAbsent = absent;
                        bestFraction = fraction;
                        selected = member;
                    }
                }
                remaining = null;
                index++;
            } while (budget.continueTurn());
            return false;
        }

        private boolean comparable(GraphPlan<K> option) {
            if (!PlanRetention.preview(option)) return false;
            int types = Integer.compare(option.missingExact().size(), selected.missingExact().size());
            if (types > 0) return false;
            // Only a checked, transferable stock inequality allows us
            // to re-prove a smaller support across conditional receipts.
            if (floor == null && option.conditionalPreview() != original.conditionalPreview()) return false;
            return floor != null && types < 0 || !RefillFrontier.provesMore(selected, option);
        }

        GraphPlan<K> result() {
            if (best < 0) return original;
            var others = ReceiptOptions.copy(original.alternatives());
            var rotated = others.range(0, best).append(RefillFrontier.flat(original))
                    .concat(others.range(best + 1, others.size()));
            var display = original.alternativesCompared() ? selected.comparedAlternatives(rotated)
                    : selected.withAlternatives(rotated);
            return original.alternativesLimited() ? display.withLimitedAlternatives() : display;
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
        // inputs, stocked forms and carriers supplied with the output.
        // The units of different commodities need not agree. A self-replenishing
        // ingredient can replace multiple purchases.
        else if (oldProduced != newProduced)
            result = oldProduced < newProduced ? retained : proposed;
        else if (oldAbsent != newAbsent)
            result = oldAbsent < newAbsent ? retained : proposed;
        else if (oldCarry != newCarry)
            result = oldCarry > newCarry ? retained : proposed;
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
