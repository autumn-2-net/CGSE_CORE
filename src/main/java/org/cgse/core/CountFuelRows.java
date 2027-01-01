// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;

/** One opening's fixed burn choices or joint run and burn equations. All rows are witness-only. */
final class CountFuelRows<K> {
    private static final class Account {
        BigInteger amount, left;
        final ExactLinearProgram.RowBuilder terms = new ExactLinearProgram.RowBuilder();

        Account(BigInteger amount) { this.left = this.amount = amount; }
    }

    private final PlanningBudget budget;
    private final RecipeCountModel<K> model;
    private final List<CountRecoveryFuel.Route<K>> routes;
    private final List<GraphRecipe<K>> recipes;
    private final Map<K, Long> opening;
    private Map<String, BigInteger> counts;
    private final int n;
    final List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
    long terms;
    final BigInteger[] runs, lower, upper;
    private final Map<K, Account> materials = new LinkedHashMap<>(), fuel = new LinkedHashMap<>();
    private Iterator<Map.Entry<K, Account>> accounts;
    private Iterator<K> in, out;
    private GraphRecipe<K> recipe;
    private BigInteger times, bound;
    private Map<K, BigInteger> offset;
    private int index, gaps;
    private enum Phase { RUNS, NEED, GREEDY, FIXED, CONSTANTS, RETURNS, BURNS, EMIT }
    private Phase phase;
    private boolean ready, phaseFuel;
    private Greedy greedy;
    BigInteger[] burns;

    CountFuelRows(RecipeCountModel<K> model, List<CountRecoveryFuel.Route<K>> routes,
                  List<GraphRecipe<K>> recipes, Map<K, Long> opening, Map<String, BigInteger> counts,
                  boolean joint, PlanningBudget budget) {
        this.model = model;
        this.routes = routes;
        this.recipes = recipes;
        this.opening = opening;
        this.counts = counts;
        this.budget = budget;
        n = routes.size();
        lower = new BigInteger[joint ? 2 * n : n];
        upper = new BigInteger[lower.length];
        runs = joint ? null : new BigInteger[n];
        if (joint) offset = new HashMap<>();
        phase = joint ? Phase.CONSTANTS : Phase.RUNS;
    }

    boolean ready() { return ready; }

    boolean step() {
        do {
            switch (phase) {
                case RUNS -> {
                    budget.charge(1);
                    var route = routes.get(index);
                    var value = counts.getOrDefault(route.id(), ZERO);
                    if (value.signum() > 0 && !seeded(route)) return true;
                    runs[index++] = value;
                    var need = fuel.computeIfAbsent(route.fuel(), key -> new Account(ZERO));
                    need.amount = ExactAmounts.addProduct(need.amount, BigInteger.valueOf(route.fuelUnits()), value);
                    if (materials.computeIfAbsent(route.catalyst(), key -> new Account(available(key))).amount.signum() < 0)
                        return true;
                    if (index == n) {
                        counts = null;
                        accounts = fuel.entrySet().iterator();
                        phase = Phase.NEED;
                    }
                }
                case NEED -> {
                    budget.charge(1);
                    var item = accounts.next();
                    var room = available(item.getKey());
                    if (room.signum() < 0) return true;
                    var need = item.getValue();
                    need.left = need.amount = need.amount.subtract(room).max(ZERO);
                    if (need.left.signum() > 0) gaps++;
                    if (!accounts.hasNext()) {
                        phase = budget.algorithmEnabled(CountRecoveryFuel.GREEDY) ? Phase.GREEDY : Phase.FIXED;
                        index = 0;
                    }
                }
                case GREEDY -> {
                    try (var service = budget.algorithm(CountRecoveryFuel.GREEDY)) {
                        if (greedy == null) greedy = new Greedy();
                        if (!greedy.step()) return false;
                        if (gaps == 0) {
                            burns = greedy.burns;
                            return ready = true;
                        }
                        greedy = null;
                        phase = Phase.FIXED;
                    }
                }
                case FIXED -> {
                    if (!budget.algorithmEnabled(CountRecoveryFuel.FIXED)) return true;
                    try (var service = budget.algorithm(CountRecoveryFuel.FIXED)) {
                        do {
                            budget.charge(1);
                            var route = routes.get(index);
                            var cat = materials.get(route.catalyst());
                            var units = BigInteger.valueOf(route.catalystUnits());
                            lower[index] = ZERO;
                            upper[index] = runs[index].min(cat.amount.divide(units));
                            cat.terms.add(index, units);
                            fuel.get(route.fuel()).terms.add(index, BigInteger.valueOf(-route.fuelUnits()));
                            index++;
                        } while (index < n && budget.continueTurn());
                    }
                    if (index == n) emit();
                }
                case CONSTANTS -> constants();
                case RETURNS -> {
                    if (!returned()) return true;
                }
                case BURNS -> {
                    // Append burn columns after all run columns, keeping the
                    // row builder ordered even for shared fuel and catalyst.
                    budget.charge(1);
                    var route = routes.get(index);
                    materials.get(route.fuel()).terms.add(n + index, BigInteger.valueOf(-route.fuelUnits()));
                    materials.get(route.catalyst()).terms.add(n + index, BigInteger.valueOf(route.catalystUnits()));
                    rows.add(ExactLinearProgram.Constraint.pair(index, BigInteger.ONE.negate(), n + index, ONE, ZERO));
                    terms += 2;
                    if (++index == n) emit();
                }
                case EMIT -> {
                    if (accounts.hasNext()) {
                        scan();
                        var account = accounts.next().getValue();
                        var row = account.terms.build(phaseFuel ? account.amount.negate() : account.amount);
                        rows.add(row);
                        terms += row.terms().size();
                    } else if (runs == null || phaseFuel) return ready = true;
                    else {
                        phaseFuel = true;
                        accounts = fuel.entrySet().iterator();
                    }
                }
            }
        } while (budget.continueTurn());
        return false;
    }


    private void emit() {
        accounts = materials.entrySet().iterator();
        phase = Phase.EMIT;
    }

    private void scan() { budget.operation(PlanningBudget.Operation.SCAN, 0); }

    private BigInteger available(K key) {
        return PlanningInventory.exactAmount(opening, key).subtract(model.goal(key));
    }

    boolean seeded(CountRecoveryFuel.Route<K> route) {
        return opening.getOrDefault(route.catalyst(), 0L) >= route.catalystUnits();
    }

    private void start(GraphRecipe<K> row) {
        recipe = row;
        in = row.inputs().keySet().iterator();
        out = row.outputs().keySet().iterator();
    }

    /** Fixed programs use the physical delta, including dispatch inputs.
     * No balance outside a touched joint row needs materialization. */
    private void constants() {
        if (recipe == null) {
            if (index == recipes.size() - n) {
                counts = null;
                index = 0;
                phase = Phase.RETURNS;
                return;
            }
            scan();
            var row = recipes.get(index++);
            times = counts.get(row.id());
            if (times != null && times.signum() != 0) start(row);
        } else if (in.hasNext() || out.hasNext()) {
            budget.charge(1);
            boolean debit = in.hasNext();
            var key = (debit ? in : out).next();
            if (!debit && recipe.inputs().containsKey(key)) return;
            long delta = recipe.outputs().getOrDefault(key, 0L) - recipe.inputs().getOrDefault(key, 0L);
            if (delta != 0) offset.merge(key, times.multiply(BigInteger.valueOf(delta)), BigInteger::add);
        } else recipe = null;
    }

    private boolean returned() {
        var route = routes.get(index);
        if (recipe == null) {
            // The isolated account has no external source or growing return.
            // Keep even an unusable route's balance rows in the local model.
            bound = seeded(route) ? null : ZERO;
            start(route.returned());
        }
        if (in.hasNext() || out.hasNext()) {
            budget.charge(1);
            boolean debit = in.hasNext();
            var key = (debit ? in : out).next();
            if (!debit && recipe.inputs().containsKey(key) || model.external.contains(key)) return true;
            if (debit && !key.equals(route.catalyst()) && !key.equals(route.fuel())) {
                // Every such input was proved raw during pair matching.
                var capacity = PlanningInventory.exactAmount(opening, key).divide(BigInteger.valueOf(recipe.inputs().get(key)));
                bound = bound == null ? capacity : bound.min(capacity);
            }
            var account = materials.computeIfAbsent(key, k -> new Account(available(k).add(offset.getOrDefault(k, ZERO))));
            account.terms.add(index, RecipeCountModel.coefficient(recipe, key));
        } else {
            if (bound == null) return false;
            budget.charge(1);
            lower[index] = lower[n + index] = ZERO;
            upper[index] = bound;
            upper[n + index] = available(route.catalyst()).max(ZERO)
                    .divide(BigInteger.valueOf(route.catalystUnits())).min(bound);
            recipe = null;
            if (++index == n) {
                index = 0;
                offset = null;
                phase = Phase.BURNS;
            }
        }
        return true;
    }

    /** Stable descending avoided fuel per catalyst. Merge only when eligible
     * runs are out of order. An already funded proposal needs no ranking. */
    private final class Greedy {
        final BigInteger[] burns = new BigInteger[n];
        private int[] order, scratch;
        private int seen, count, next, width = 1, left, mid, right, end, write;
        private boolean sorted = true;

        boolean step() {
            while (gaps > 0) {
                budget.charge(1);
                if (seen < n) collect(seen++);
                else if (!sorted && width < count) merge();
                else if (next < count) burn(order[next++]);
                else break;
                if (!budget.continueTurn()) return false;
            }
            return true;
        }

        private void collect(int i) {
            if (runs[i].signum() == 0 || fuel.get(routes.get(i).fuel()).amount.signum() == 0) return;
            if (order == null) order = new int[n];
            if (sorted && count > 0 && compare(order[count - 1], i) < 0) sorted = false;
            order[count++] = i;
        }

        private int compare(int a, int b) {
            return CountRecoveryFuel.compareRates(routes.get(a), routes.get(b));
        }

        private void merge() {
            if (scratch == null) scratch = new int[count];
            if (write == end) {
                left = write;
                mid = right = left + Math.min(width, count - left);
                end = mid + Math.min(width, count - mid);
            }
            scratch[write++] = right == end || left < mid && compare(order[left], order[right]) >= 0
                    ? order[left++] : order[right++];
            if (write == count) {
                var old = order;
                order = scratch;
                scratch = old;
                width += Math.min(width, count - width);
                write = end = 0;
            }
        }

        private void burn(int i) {
            var route = routes.get(i);
            var gap = fuel.get(route.fuel());
            if (gap.left.signum() <= 0) return;
            var available = materials.get(route.catalyst());
            var cost = BigInteger.valueOf(route.fuelUnits());
            var cat = BigInteger.valueOf(route.catalystUnits());
            var capacity = available.left.divide(cat).min(runs[i]);
            var amount = capacity.min(CheckedAmounts.ceilDiv(gap.left, cost));
            if (amount.signum() == 0) return;
            burns[i] = amount;
            available.left = available.left.subtract(cat.multiply(amount));
            gap.left = gap.left.subtract(cost.multiply(amount));
            if (gap.left.signum() <= 0) gaps--;
        }
    }
}
