// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Try to attain propagated supply bounds. Reverse activation order means all
 * consumers already placed their claims before a finite supplier is visited.
 * Independent upper bounds may double-spend shared stock, so subtract existing
 * claims before assigning another batch. A miss has no proof value.
 */
final class SupplySchedule<K> implements AutoCloseable {
    private final ConservationSupply.Limits<K> limits;
    private final Set<String> excluded;
    private final List<GraphRecipe<K>> exits;
    private final Map<K, Long> stock;
    private final List<Source<K>> activated;
    private final PlanningBudget budget;
    private final Map<K, BigInteger> demand = new LinkedHashMap<>();
    private final Deque<PlanStep> ordered = new ArrayDeque<>();
    private final Map<String, GraphRecipe<K>> chosen = new LinkedHashMap<>();

    // start is the first position of a topological wave, not a depth cutoff.
    record Source<K>(GraphRecipe<K> recipe, BigInteger runs, int start) {}
    private record Offer<K>(GraphRecipe<K> recipe, double share) {}
    private final PriorityQueue<Offer<K>> pending = new PriorityQueue<>(this::compare);
    private int cursor, open, first;
    private long bytes;

    private int compare(Offer<K> a, Offer<K> b) {
        budget.operation(PlanningBudget.Operation.SCAN, 0);
        int order = Double.compare(b.share(), a.share());
        if (order != 0) return order;
        order = Integer.compare(b.recipe().inputs().size(), a.recipe().inputs().size());
        if (order != 0) return order;
        return a.recipe().id().compareTo(b.recipe().id());
    }

    SupplySchedule(List<Source<K>> activated, ConservationSupply.Limits<K> limits,
                   List<GraphRecipe<K>> exits, Set<String> excluded, Map<K, Long> stock,
                   K target, BigInteger required, PlanningBudget budget, long bytes) {
        this.activated = activated;
        this.limits = limits;
        this.exits = exits;
        this.excluded = excluded;
        this.stock = stock;
        this.budget = budget;
        this.bytes = bytes;
        this.cursor = activated.size() + exits.size();
        adjust(target, required);
    }

    private void adjust(K key, BigInteger delta) {
        BigInteger held = PlanningInventory.exactAmount(stock, key);
        BigInteger before = demand.getOrDefault(key, BigInteger.ZERO);
        BigInteger after = before.add(delta);
        if (before.compareTo(held) > 0) open--;
        if (after.compareTo(held) > 0) open++;
        demand.put(key, after);
    }

    private enum Stage { SELECT, RANK, NEED, LIMIT, DEBIT, CREDIT }
    private Stage stage = Stage.SELECT;
    private Iterator<Map.Entry<K, Long>> ports;
    private GraphRecipe<K> recipe;
    private BigInteger runs;
    private boolean needed;
    private double score;

    private void select() {
        budget.charge(1);
        runs = BigInteger.ZERO;
        if (cursor > activated.size()) {
            recipe = exits.get(--cursor - activated.size());
            if (excluded.contains(recipe.id()) || !recipe.configurationInputs().isEmpty()) return;
        } else if (cursor == first && !pending.isEmpty()) {
            recipe = pending.remove().recipe();
        } else {
            var source = activated.get(--cursor);
            recipe = source.recipe();
            first = source.start();
            if (first < cursor || !pending.isEmpty()) {
                score = 0;
                needed = false;
                runs = source.runs();
                stage = Stage.RANK;
            }
        }
        if (stage != Stage.RANK) stage = Stage.NEED;
        ports = recipe.outputs().entrySet().iterator();
    }

    private void visit(K key, long amount) {
        switch (stage) {
            case RANK, NEED -> {
                BigInteger due = demand.get(key);
                if (due == null) return;
                BigInteger gap = due.subtract(PlanningInventory.exactAmount(stock, key));
                if (gap.signum() <= 0) return;
                if (stage == Stage.NEED) {
                    runs = runs.max(CheckedAmounts.ceilDiv(gap, BigInteger.valueOf(amount)));
                    return;
                }
                // Only ranking uses approximate shares. Both capacity and
                // the resulting physical batch count stay exact.
                needed = true;
                var total = limits.produced(key);
                var part = runs.multiply(BigInteger.valueOf(amount));
                int shift = Math.max(0, total.bitLength() - Long.SIZE);
                score += part.shiftRight(shift).doubleValue() / total.shiftRight(shift).doubleValue();
            }
            case LIMIT -> {
                BigInteger limit = limits.upper(key);
                if (limit == null) {
                    var produced = limits.produced(key);
                    limit = PlanningInventory.exactAmount(stock, key);
                    if (produced != null) limit = limit.add(produced);
                }
                BigInteger room = limit.subtract(demand.getOrDefault(key, BigInteger.ZERO));
                runs = runs.min(room.divide(BigInteger.valueOf(amount)));
                if (runs.signum() <= 0) stage = Stage.SELECT;
            }
            case DEBIT, CREDIT -> adjust(key, runs.multiply(BigInteger.valueOf(stage == Stage.DEBIT ? amount : -amount)));
            default -> throw new IllegalStateException();
        }
    }

    private void next() {
        switch (stage) {
            case RANK -> {
                if (needed) pending.add(new Offer<>(recipe, score));
                stage = Stage.SELECT;
            }
            case NEED, LIMIT -> {
                if (runs.signum() <= 0) stage = Stage.SELECT;
                else {
                    stage = stage == Stage.NEED ? Stage.LIMIT : Stage.DEBIT;
                    ports = recipe.inputs().entrySet().iterator();
                }
            }
            case DEBIT -> {
                stage = Stage.CREDIT;
                ports = recipe.outputs().entrySet().iterator();
            }
            case CREDIT -> {
                chosen.put(recipe.id(), recipe);
                ordered.addFirst(PlanStep.batch(recipe.id(), runs));
                stage = Stage.SELECT;
            }
            default -> throw new IllegalStateException();
        }
    }

    boolean step() {
        do {
            // The open count can reach zero in the middle of a multi-output
            // credit. Only a complete batch may be handed to verification.
            if (stage == Stage.SELECT) {
                if (open == 0 || cursor == 0 && pending.isEmpty()) return true;
                select();
            } else if (ports.hasNext()) {
                budget.charge(1);
                var port = ports.next();
                visit(port.getKey(), port.getValue());
            } else next();
        } while (budget.continueTurn());
        return stage == Stage.SELECT && open == 0;
    }

    boolean funded() { return stage == Stage.SELECT && open == 0 && !ordered.isEmpty(); }
    PlanStep steps() { return new PlanStep.Sequence(List.copyOf(ordered)); }
    Map<String, GraphRecipe<K>> bindings() { return chosen; }

    @Override public void close() {
        budget.release(bytes);
        bytes = 0;
    }
}
