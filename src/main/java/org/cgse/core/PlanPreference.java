// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Costs retain their resource units. Only verified, equally specified goals are comparable. */
final class PlanPreference<K> {

    private final List<Map<K, BigInteger>> materials;
    private final Details<K> details;

    private record Details<K>(Map<K, BigInteger> consumed, Map<K, BigInteger> peaks, BigInteger executions) {

        private Details {
            consumed = Map.copyOf(consumed);
            peaks = Map.copyOf(peaks);
        }
    }

    private PlanPreference(Map<K, BigInteger> missing, Map<K, BigInteger> consumed,
                           Map<K, BigInteger> required, Map<K, BigInteger> seeds,
                           Map<K, BigInteger> peaks, BigInteger executions) {
        materials = List.of(Map.copyOf(missing), Map.copyOf(required), Map.copyOf(seeds));
        details = new Details<>(consumed, peaks, executions);
    }

    static <K> PlanPreference<K> of(GraphPlan<K> plan, SequenceSummary<K> summary, BigInteger executions) {
        Map<K, BigInteger> consumed = new LinkedHashMap<>(), peaks = new LinkedHashMap<>();
        Set<K> keys = summary.keys();
        keys.addAll(plan.initialExact().keySet());
        for (K key : keys) {
            put(consumed, key, summary.delta(key).negate().max(BigInteger.ZERO));
            put(peaks, key, plan.initialExact().getOrDefault(key, BigInteger.ZERO).add(summary.peak(key)));
        }
        return new PlanPreference<>(plan.missingExact(), consumed, plan.initialExact(), ExactAmounts.copy(plan.seeds()), peaks, executions);
    }

    /** A paid physical fold is a lower bound on the opening inventory and
     * the final peaks. Startup and delivery requirements can increase that
     * opening. The actual word supplies the net use and execution count.
     * Never infer them from the vector that proposed this word. */
    final class ReplayBound {
        private final SummaryComputation.Fold<K> fold;
        private final Iterator<K> keys;
        private final Iterator<Map.Entry<K, Long>> reserves;
        private final Coverage opening = new Coverage(), seed = new Coverage();
        private final Coverage use = new Coverage(), peak = new Coverage();
        private boolean complete, dominated;

        ReplayBound(SummaryComputation.Fold<K> fold, Map<K, Long> requiredSeeds) {
            this.fold = fold;
            keys = fold.summary().delta().keySet().iterator();
            reserves = requiredSeeds.entrySet().iterator();
            // Only a fully priced, funded incumbent can exclude a replay.
            complete = !materials.get(0).isEmpty();
        }

        boolean complete() { return complete; }
        boolean dominated() { return dominated; }

        void advance(PlanningBudget budget) {
            if (complete) return;
            try {
                scan(budget);
            } catch (RuntimeException failure) {
                // A throwing key may have consumed a cursor position. Retire
                // this optional comparison and leave verification intact.
                complete = true;
                PlanRetention.checkStop(failure);
                budget.note("count_improvement", "price_skipped; failure=" + failure.getClass().getName());
            }
        }

        private void scan(PlanningBudget budget) {
            do {
                if (keys.hasNext()) {
                    budget.charge(1);
                    K key = keys.next();
                    var summary = fold.summary();
                    var base = summary.required(key);
                    if (!opening.cover(base, materials.get(1).get(key))) {
                        complete = true;
                        return;
                    }
                    use.cover(summary.delta(key).negate().max(BigInteger.ZERO), details.consumed().get(key));
                    peak.cover(base.add(summary.peak(key)), details.peaks().get(key));
                    if (keys.hasNext() || reserves.hasNext() && opening.compare(materials.get(1)) == 0) continue;
                } else if (reserves.hasNext()) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    var entry = reserves.next();
                    seed.cover(BigInteger.valueOf(entry.getValue()), materials.get(2).get(entry.getKey()));
                    if (reserves.hasNext()) continue;
                }
                int comparison = opening.compare(materials.get(1));
                if (comparison == 0) comparison = seed.compare(materials.get(2));
                if (comparison == 0) comparison = fold.executions().compareTo(details.executions());
                if (comparison == 0) comparison = use.compare(details.consumed());
                if (comparison == 0) comparison = peak.compare(details.peaks());
                dominated = comparison >= 0;
                complete = true;
                return;
            } while (!budget.yieldRequested());
        }
    }

    /** Each sparse key occurs once. A larger amount on another material
     * cannot pay for an absent or smaller entry of the incumbent. */
    private static final class Coverage {
        private int covered;
        private boolean larger;

        boolean cover(BigInteger lower, BigInteger saved) {
            if (saved == null) larger |= lower.signum() > 0;
            else {
                int result = lower.compareTo(saved);
                if (result < 0) return false;
                larger |= result > 0;
                covered++;
            }
            return true;
        }

        int compare(Map<?, ?> incumbent) {
            return covered != incumbent.size() ? -1 : larger ? 1 : 0;
        }
    }

    /** Order locally, with the same priority as preferredTo. A trial may
     * suspend in the union of ports, a compressed repeat or a comparison.
     * Retain the incumbent's computed prefix across all its challengers. */
    static final class Regional<K> {
        final RegionSelection.Choice<K> choice;
        private final BigInteger runs, preceding;
        private final List<Set<K>> ports;
        private final Map<K, BigInteger> missing = new LinkedHashMap<>(), required = new LinkedHashMap<>();
        private final Map<K, BigInteger> consumed = new LinkedHashMap<>(), peaks = new LinkedHashMap<>();
        private int group, dimension, absent;
        private Iterator<K> keys;
        private PlanCountComputation counting;
        private Iterator<BigInteger> counts;
        private BigInteger executions;
        private Vector<K> comparing;
        boolean funded = true, preferred;

        Regional(RegionSelection.Choice<K> choice, Set<K> produced) {
            this.choice = choice;
            runs = choice.runs();
            preceding = runs.subtract(BigInteger.ONE).max(BigInteger.ZERO);
            var summary = choice.summary();
            ports = List.of(produced, summary.required().keySet(), summary.delta().keySet());
        }

        boolean price(Map<K, BigInteger> demand, Map<K, Long> stock, Set<K> external,
                      Map<K, Long> credits, PlanningBudget budget) {
            while (group < ports.size()) {
                if (keys == null) keys = ports.get(group).iterator();
                if (!keys.hasNext()) { keys = null; group++; continue; }
                K key = keys.next();
                if (group > 0 && (ports.get(0).contains(key) || group == 2 && ports.get(1).contains(key))) {
                    budget.wordOperations(0, 1);
                } else {
                    budget.charge(1);
                    var delta = choice.summary().delta(key);
                    var net = delta.multiply(runs);
                    var prefix = runs.signum() == 0 ? BigInteger.ZERO : choice.summary().required(key)
                            .add(delta.negate().max(BigInteger.ZERO).multiply(preceding));
                    long extra = Math.max(0, choice.seeds().getOrDefault(key, 0L) - credits.getOrDefault(key, 0L));
                    var goal = demand.getOrDefault(key, BigInteger.ZERO).add(BigInteger.valueOf(extra));
                    var start = prefix.max(goal.subtract(net)).max(BigInteger.ZERO);
                    put(required, key, start);
                    if (!external.contains(key)) {
                        var deficit = start.subtract(PlanningInventory.exactAmount(stock, key));
                        if (deficit.signum() > 0) {
                            missing.put(key, deficit);
                            if (group == 0) {
                                funded = false;
                                if (stock.getOrDefault(key, 0L) == 0) absent++;
                            }
                        }
                    }
                }
                if (budget.yieldRequested()) return false;
            }
            return true;
        }

        private boolean details(PlanningBudget budget) {
            if (executions != null) return true;
            if (counting == null) counting = new PlanCountComputation(choice.body());
            if (counts == null) {
                if (!counting.step(budget)) return false;
                counts = counting.result().values().iterator();
            }
            while (counts.hasNext()) {
                budget.charge(1);
                total = total.add(counts.next());
                if (budget.yieldRequested()) return false;
            }
            while (group < 2 * ports.size()) {
                if (keys == null) keys = ports.get(group - ports.size()).iterator();
                if (!keys.hasNext()) { keys = null; group++; continue; }
                budget.charge(1);
                var key = keys.next();
                var delta = choice.summary().delta(key);
                put(consumed, key, delta.multiply(runs).negate().max(BigInteger.ZERO));
                put(peaks, key, required.getOrDefault(key, BigInteger.ZERO).add(runs.signum() == 0 ? BigInteger.ZERO :
                        choice.summary().peak(key).add(delta.max(BigInteger.ZERO).multiply(preceding))));
                if (budget.yieldRequested()) return false;
            }
            executions = total.multiply(runs);
            counting = null;
            counts = null;
            return true;
        }

        private BigInteger total = BigInteger.ZERO;

        private Map<K, ? extends Number> vector(int at) {
            return switch (at) {
                case 0 -> missing;
                case 1 -> required;
                case 2 -> choice.seeds();
                case 4 -> consumed;
                case 5 -> peaks;
                default -> throw new IllegalStateException();
            };
        }

        boolean compareTo(Regional<K> prior, PlanningBudget budget) {
            if (prior == null) return preferred = true;
            while (dimension < 6) {
                if (dimension == 3) {
                    if (!details(budget) || !prior.details(budget)) return false;
                    int order = executions.compareTo(prior.executions);
                    if (order != 0) { preferred = order < 0; return true; }
                } else {
                    if (comparing == null) comparing = new Vector<>(vector(dimension), prior.vector(dimension), budget);
                    if (!comparing.advance()) return false;
                    if (comparing.smaller || comparing.larger) {
                        // Absent catalyst types break incomparable ties only.
                        preferred = comparing.smaller && (!comparing.larger || absent < prior.absent);
                        comparing = null;
                        return true;
                    }
                    comparing = null;
                }
                dimension++;
                if (budget.yieldRequested()) return false;
            }
            return true;
        }
    }

    private static final class Vector<K> extends RefillComparison<K> {
        boolean smaller, larger;

        Vector(Map<K, ? extends Number> left, Map<K, ? extends Number> right, PlanningBudget budget) {
            super(budget);
            compare(left, right);
        }

        @Override void observe(K key, BigInteger value, boolean reverse, int order) {
            smaller |= order < 0;
            larger |= order > 0;
        }

        @Override boolean omitReverse(Map<K, ? extends Number> other, int unseen) {
            return unseen == 0 || smaller && larger;
        }
    }

    /** A failed full score still leaves the first four objectives on the
     * verified plans. As with preferredTo, stop at incomparable vectors. */
    static <K> boolean preferredPrefix(GraphPlan<K> next, BigInteger nextWork,
                                       GraphPlan<K> saved, BigInteger savedWork) {
        int missing = compare(next.missingExact(), saved.missingExact());
        if (missing != 0) return missing < 0;
        int inputs = compare(next.initialExact(), saved.initialExact());
        if (inputs != 0) return inputs < 0;
        if (!next.seeds().equals(saved.seeds()))
            return compare(ExactAmounts.copy(next.seeds()), ExactAmounts.copy(saved.seeds())) < 0;
        return nextWork != null && savedWork != null && nextWork.compareTo(savedWork) < 0;
    }

    /** Deficits, committed inventory, seeds, operations, then net use and peaks; never sum unlike units. */
    boolean preferredTo(PlanPreference<K> other) {
        for (int i = 0; i < materials.size(); i++) {
            int comparison = compare(materials.get(i), other.materials.get(i));
            if (comparison != 0) return comparison < 0;
        }
        Details<K> left = details, right = other.details;
        int work = left.executions().compareTo(right.executions());
        if (work != 0) return work < 0;
        // Do not recycle a surplus merely to lower net use: with identical
        // input requirements, keeping the surplus and doing less work wins.
        int use = compare(left.consumed(), right.consumed());
        return use < 0 || use == 0 && compare(left.peaks(), right.peaks()) < 0;
    }

    /** -1 / 0 / 1 mean smaller / equal / larger; 2 means incomparable. */
    private static <K> int compare(Map<K, BigInteger> left, Map<K, BigInteger> right) {
        boolean smaller = false, larger = false;
        Set<K> keys = new HashSet<>(left.keySet());
        keys.addAll(right.keySet());
        for (K key : keys) {
            int comparison = left.getOrDefault(key, BigInteger.ZERO).compareTo(right.getOrDefault(key, BigInteger.ZERO));
            smaller |= comparison < 0;
            larger |= comparison > 0;
            if (smaller && larger) return 2;
        }
        return smaller ? -1 : larger ? 1 : 0;
    }

    private static <K> void put(Map<K, BigInteger> values, K key, BigInteger amount) {
        if (amount.signum() != 0) values.put(key, amount);
    }
}
