// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * One finite box of purchases 0 <= p <= cap. Eliminating p from a
 * feasibility question is exact for consumable terminals: every prefix
 * must be funded from stock + cap. A view involving startup requirements
 * is a proposal only. In either case the charged vector is recomputed on
 * original stock, after recovering an order. This class owns no search
 * algorithm, continuation budget, proof journal or global bound.
 */
final class CountFunding<K> implements AutoCloseable {
    private final GraphCompiler<K> compiler;
    private final K target;
    private final long amount, started;
    private final Map<K, Long> stock, seeds;
    private final Set<K> external;
    private final Set<String> excluded;
    private final boolean preserve, force;
    private final PlanningBudget budget;
    private final Map<K, BigInteger> caps;
    private final Iterator<Map.Entry<K, BigInteger>> credit;
    private PlanningInventory.TopUp<K> inputs;
    private IntegerCountSearch<K> counts;
    private RefillWitnessCheck<K> check;
    private Iterator<Map.Entry<K, BigInteger>> opening;
    private final Map<K, BigInteger> bill = new LinkedHashMap<>();
    private GraphPlan<K> word, proposal, result;
    private long memory, retained;
    private boolean complete;
    private int attained;

    CountFunding(GraphCompiler<K> compiler, K target, long amount, Map<K, Long> stock, Map<K, Long> seeds,
                 Set<K> external, Set<String> excluded, boolean preserve, boolean force,
                 Map<K, BigInteger> caps, PlanningBudget budget, long started) {
        this.compiler = compiler;
        this.target = target;
        this.amount = amount;
        this.stock = stock;
        this.seeds = seeds;
        this.external = external;
        this.excluded = excluded;
        this.preserve = preserve;
        this.force = force;
        this.caps = caps;
        this.budget = budget;
        this.started = started;
        credit = caps.entrySet().iterator();
        long bytes = 512L + 192L * stock.size() + 384L * caps.size();
        if (caps.isEmpty() || !budget.tryReserveSpare(bytes)) complete = true;
        else {
            memory = bytes;
            inputs = new PlanningInventory.TopUp<>(stock);
        }
    }

    boolean step() {
        if (complete) return true;
        // Only the active worker enters the projection. Never attach to
        // original-stock channels or export a projected negative result.
        var before = budget.failureDetail();
        try (var scope = budget.projection()) {
            budget.checkpoint();
            return complete = advance();
        } catch (PlanningBudget.Exhausted limit) {
            if (limit.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw limit;
            budget.failureDetail(before);
            return complete = true;
        }
    }

    private boolean advance() {
        if (inputs != null) {
            do {
                budget.compilationScan();
                if (inputs.copyNext()) continue;
                if (credit.hasNext()) {
                    var item = credit.next();
                    if (item.getValue().signum() <= 0 || external.contains(item.getKey())) return true;
                    inputs.add(item.getKey(), item.getValue());
                } else {
                    counts = new IntegerCountSearch<>(compiler, target, amount, inputs.finish(), seeds,
                            external, excluded, preserve, force, budget, started);
                    inputs = null;
                    return false;
                }
            } while (budget.continueTurn());
            return false;
        }
        if (counts != null) {
            boolean done = counts.step();
            var candidate = counts.confirmedPlan();
            if (candidate == null && !done) return false;
            if (candidate == null || !candidate.feasible()) return true;
            long bytes = 1024L + 512L * candidate.recipes().size() +
                    320L * (candidate.initialExact().size() + candidate.seeds().size() + caps.size());
            if (!budget.tryReserveSpare(bytes)) return true;
            retained = bytes;
            word = candidate;
            counts.close();
            counts = null;
            opening = word.initialExact().entrySet().iterator();
            return false;
        }
        if (opening != null) {
            do {
                if (!opening.hasNext()) {
                    proposal = GraphPlan.ownedRefill(word, word.steps(), word.recipes(), word.initialExact(),
                            bill, bill.isEmpty() ? GraphPlan.Result.FEASIBLE_NOT_PROVEN_OPTIMAL :
                                    GraphPlan.Result.MISSING_INPUT, budget.nodes());
                    check = new RefillWitnessCheck<>(compiler, stock, external, seeds, excluded, force, budget);
                    opening = null;
                    return false;
                }
                budget.check();
                var item = opening.next();
                K key = item.getKey();
                if (external.contains(key)) continue;
                var shortfall = item.getValue().subtract(PlanningInventory.exactAmount(stock, key));
                if (shortfall.signum() <= 0) continue;
                int comparison = shortfall.compareTo(caps.getOrDefault(key, BigInteger.ZERO));
                if (comparison > 0) return true;
                if (comparison == 0) attained++;
                bill.put(key, shortfall);
            } while (budget.continueTurn());
            return false;
        }
        if (!check.reprice(proposal)) return false;
        if (check.accepted()) result = proposal;
        return true;
    }

    GraphPlan<K> result() { return result; }

    boolean atCap() { return result != null && attained == caps.size(); }

    long takeCharge() {
        if (result == null) throw new IllegalStateException();
        long bytes = retained;
        retained = 0;
        return bytes;
    }

    @Override public void close() {
        if (counts != null) {
            try (var scope = budget.projection()) { counts.close(); }
            counts = null;
        }
        if (check != null) check.reset();
        check = null;
        inputs = null;
        budget.release(memory + retained);
        memory = retained = 0;
        complete = true;
    }
}
