// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Relax an upper bound on startup loans to an ordinary coverability
 * query. Keep the actual quantity caps separate from the marking.
 * A search can refute this relaxation, never certify an execution in it.
 */
final class SeedFunding<K> {
    private final GraphPlan<K> original;
    private final Map<K, Long> stock, mandatory;
    private final boolean force, externalTarget;
    private final PlanningBudget budget;
    private final Map<K, BigInteger> raw = new LinkedHashMap<>(), limits = new LinkedHashMap<>();
    private final Set<K> debited = new HashSet<>();
    private boolean targetInput, physicalTargetInput;
    private int row;

    SeedFunding(GraphPlan<K> original, Map<K, Long> stock, Map<K, Long> mandatory,
            boolean force, boolean externalTarget, PlanningBudget budget) {
        this.original = original;
        this.stock = stock;
        this.mandatory = mandatory;
        this.force = force;
        this.externalTarget = externalTarget;
        this.budget = budget;
    }

    // An off-route action cannot increase an ancestor's balance: it
    // would itself be a producer. But spending that key can change the
    // role of a loan. Project only the relevant debits. Use a frozen
    // consumer index if one exists, otherwise make one resumable scan.
    private Set<K> undecided;
    private int[] consumers;
    private K inspecting;

    boolean projected(GraphCompiler<K> compiler, int seen, Set<String> excluded, Set<K> discovered, Set<K> external) {
        var catalog = compiler.catalog();
        if (undecided == null) {
            undecided = new LinkedHashSet<>();
            for (K key : discovered) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (external.contains(key) || force && key.equals(original.target())) continue;
                var cash = spendable(key);
                if (cash.signum() == 0) continue;
                if (debited.contains(key) || key.equals(original.target())) raw.put(key, cash);
                else if (seen < catalog.size()) undecided.add(key);
            }
            debited.clear();
        }
        if (undecided.isEmpty()) return true;
        if (row == 0 && consumers == null) {
            inspecting = undecided.iterator().next();
            consumers = compiler.knownConsumers(inspecting);
        }
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        if (consumers != null) {
            if (row < consumers.length) {
                var recipe = catalog.get(consumers[row++]);
                if (excluded.contains(recipe.id()) || !spends(recipe, inspecting)) return false;
                raw.put(inspecting, spendable(inspecting));
            }
            undecided.remove(inspecting);
            row = 0;
            consumers = null;
        } else {
            var recipe = catalog.get(row++);
            if (!excluded.contains(recipe.id())) for (K key : recipe.inputs().keySet()) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                if (undecided.contains(key) && spends(recipe, key)) {
                    raw.put(key, spendable(key));
                    undecided.remove(key);
                }
            }
            if (row == catalog.size()) return true;
        }
        return undecided.isEmpty();
    }

    private boolean spends(GraphRecipe<K> recipe, K key) {
        return recipe.inputs().get(key) > recipe.outputs().getOrDefault(key, 0L);
    }

    void observe(GraphRecipe<K> recipe) {
        K root = original.target();
        if (recipe.inputs().containsKey(root)) {
            targetInput = true;
            physicalTargetInput |= recipe.inputs().get(root) > recipe.reusableInputs().getOrDefault(root, 0L);
        }
        for (K key : recipe.inputs().keySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (spends(recipe, key)) debited.add(key);
        }
    }

    boolean hasTargetInput() { return targetInput; }

    boolean canSpend(K key) { return raw.containsKey(key); }

    // In a preview the bill can buy both a retained unit and a spent
    // unit of the same material. Keep those accounts distinct.
    private BigInteger spendable(K key) {
        var paid = original.missingExact().getOrDefault(key, BigInteger.ZERO);
        var retained = BigInteger.valueOf(original.seeds().getOrDefault(key, 0L));
        return PlanningInventory.exactAmount(stock, key).add(paid.subtract(retained).max(BigInteger.ZERO));
    }

    // A type challenge may increase any retained quantity. A quantity
    // challenge may not increase any coordinate. In a preview a loan
    // may exceed the initial stock, but the extra units must come back.
    BigInteger opening(K key, BigInteger limit) {
        var available = raw.getOrDefault(key, BigInteger.ZERO);
        return original.feasible() ? available.max(limit.min(PlanningInventory.exactAmount(stock, key))) :
                available.add(limit);
    }

    void allow(Map<K, BigInteger> supply, K key, BigInteger cap) {
        limits.put(key, cap);
        supply.put(key, opening(key, cap));
    }

    Map<K, BigInteger> start() {
        limits.clear();
        return new LinkedHashMap<>(raw);
    }

    Map<K, BigInteger> typeTrial() {
        var base = start();
        for (K key : mandatory.keySet()) allow(base, key, ExactAmounts.LONG_MAX);
        return base;
    }

    boolean allowed(Map<K, Long> seeds) {
        for (var entry : seeds.entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (BigInteger.valueOf(entry.getValue()).compareTo(limits.getOrDefault(entry.getKey(), BigInteger.ZERO)) > 0)
                return false;
        }
        return true;
    }

    boolean covers(K key, BigInteger need, long retained) {
        var available = original.feasible() ? PlanningInventory.exactAmount(stock, key) :
                spendable(key).add(BigInteger.valueOf(retained));
        return need.compareTo(available) <= 0;
    }

    Set<K> selected() { return limits.keySet(); }

    // A net-consuming word may still need bridge financing. Declare
    // every such paid unit explicitly; recheck its return after delivery.
    BigInteger unfundedPrefix(K key, BigInteger need) {
        return original.feasible() ? BigInteger.ZERO : need.subtract(spendable(key)).max(BigInteger.ZERO);
    }

    private BigInteger forcedGain() {
        K key = original.target();
        var delivery = BigInteger.valueOf(original.amount());
        // External supply can cover the entire reserve, never the
        // obligation to manufacture. With target inputs we use a
        // separate gross output place and verify net gain on replay.
        if (externalTarget) return delivery;
        var gain = delivery.subtract(spendable(key));
        if (original.feasible()) gain = gain.add(BigInteger.valueOf(mandatory.getOrDefault(key, 0L)));
        return gain.max(physicalTargetInput ? BigInteger.ONE : delivery);
    }

    boolean needsOutput() {
        return force && targetInput && (externalTarget ||
                forcedGain().compareTo(BigInteger.valueOf(original.amount())) < 0);
    }

    Map<K, BigInteger> goals(Map<K, BigInteger> supplied) {
        Map<K, BigInteger> goals = new LinkedHashMap<>();
        supplied.forEach((key, value) -> {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            var repay = value.subtract(raw.getOrDefault(key, BigInteger.ZERO));
            if (mandatory.containsKey(key)) repay = repay.max(BigInteger.valueOf(mandatory.get(key)));
            if (repay.signum() > 0) goals.put(key, repay);
        });
        K key = original.target();
        BigInteger delivery = BigInteger.valueOf(original.amount());
        if (force) {
            // Keep only the prefix loan in the marking. The rest of
            // available target stock can pay for delivery. With gross
            // target inputs net gain need only be positive. Recheck the
            // physical production obligation on the recovered word.
            BigInteger gain = forcedGain();
            goals.put(key, supplied.getOrDefault(key, BigInteger.ZERO).add(gain));
        } else goals.merge(key, delivery, BigInteger::add);
        return goals;
    }

    boolean displacesIncumbent(Set<K> purchased) {
        for (var entry : original.seeds().entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            K loan = entry.getKey();
            if ((raw.containsKey(loan) || purchased.contains(loan)) &&
                    BigInteger.valueOf(entry.getValue()).compareTo(limits.getOrDefault(loan, BigInteger.ZERO)) > 0) {
                return true;
            }
        }
        return false;
    }
}
