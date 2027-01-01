// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.Function;

/**
 * Optimistic supply on a fixed incidence table. A material has a finite bound
 * only once every producer has contributed. Its consumers run at most once,
 * after the last consumed input becomes finite. Independent bounds may spend
 * the same stock twice. Only a shortfall is conclusive.
 */
final class ConservationSupply<K> implements AutoCloseable {
    // The optional scheduler borrows the same coordinates after propagation.
    // A null entry denotes an unknown bound, distinct from a proven zero.
    static final class Limits<K> {
        private final Map<K, Integer> ids;
        private final BigInteger[] upper, produced;

        Limits(Map<K, Integer> ids) {
            this.ids = ids;
            upper = new BigInteger[ids.size()];
            produced = new BigInteger[ids.size()];
        }

        BigInteger upper(K key) { return upper[ids.get(key)]; }
        BigInteger produced(K key) { return produced[ids.get(key)]; }
    }

    private final ConservationPorts<K> ports;
    private final List<GraphRecipe<K>> recipes;
    private final List<K> keys;
    private final Map<K, Long> stock;
    private final Set<K> external;
    private final Iterator<K> goals;
    private final Function<K, BigInteger> goal;
    private final PlanningBudget budget;
    private final boolean offer;
    private final Limits<K> limits;
    private final int[] credited, supplied, ready;
    private int head, tail, columnCursor, terminals, edge;
    private IntRow consumers;
    private GraphRecipe<K> row;
    private Iterator<Map.Entry<K, Long>> inputs, outputs;
    private BigInteger runs, largestOutput = BigInteger.ZERO;
    private boolean bounded, coproduct, started, blocked;
    private List<SupplySchedule.Source<K>> activated;
    private int waveEnd, start;
    private long workspace, numeric, trace;

    ConservationSupply(ConservationPorts<K> ports, List<GraphRecipe<K>> recipes, Map<K, Long> stock,
                       Set<K> external, Set<K> required, Function<K, BigInteger> goal,
                       PlanningBudget budget) {
        this.ports = ports;
        this.recipes = recipes;
        this.keys = ports.keys();
        this.terminals = ports.terminals();
        this.stock = stock;
        this.external = external;
        this.goals = required.iterator();
        this.goal = goal;
        this.budget = budget;
        this.offer = required.isEmpty();
        long counters = 128L + 8L * recipes.size() + 4L * keys.size();
        long values = 2 * ConservationElimination.rowBytes(keys.size(), 0);
        budget.reserve(counters + values);
        workspace = counters;
        numeric = values;
        limits = new Limits<>(ports.ids());
        credited = new int[keys.size()];
        supplied = new int[recipes.size()];
        ready = new int[recipes.size()];
    }

    // No partial wave or partially notified material can pass this boundary.
    boolean settled() { return started && row == null && consumers == null && head == tail && !blocked; }
    boolean blocked() { return blocked; }
    boolean boundedInputsOnly() { return bounded && limits.upper[0] == null; }
    BigInteger singleSourceLimit() {
        return coproduct || limits.upper[0] == null || limits.produced[0] == null ? null : largestOutput;
    }

    boolean step() {
        if (blocked || settled()) return true;
        do {
            if (consumers != null) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                int consumer = consumers.get(edge++);
                if (++supplied[consumer] == ports.dependencies(consumer)) ready[tail++] = consumer;
                if (edge == consumers.size()) consumers = null;
            } else if (!started) {
                if (goals.hasNext()) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    K key = goals.next();
                    if (!limits.ids.containsKey(key) && !external.contains(key))
                        blocked = PlanningInventory.exactAmount(stock, key).compareTo(goal.apply(key)) < 0;
                } else if (terminals != 0) {
                    budget.operation(PlanningBudget.Operation.SCAN, 0);
                    int column = columnCursor++;
                    if (ports.producers(column) == 0) {
                        terminals--;
                        K key = keys.get(column);
                        if (!external.contains(key)) publish(column, key, PlanningInventory.exactAmount(stock, key));
                    }
                } else {
                    started = true;
                    // Dropping the optional activation trace cannot affect a bound.
                    if (tail > 0 && offer) {
                        long bytes = 128L + 96L * recipes.size();
                        if (budget.tryReserveSpare(bytes)) {
                            trace = bytes;
                            activated = new ArrayList<>();
                        }
                    }
                }
            } else if (row == null) {
                budget.charge(1);
                if (activated != null && head == waveEnd) {
                    waveEnd = tail;
                    start = activated.size();
                }
                row = recipes.get(ready[head++]);
                inputs = row.inputs().entrySet().iterator();
                runs = null;
            } else if (inputs != null) {
                if (inputs.hasNext()) input(inputs.next());
                else {
                    inputs = null;
                    // No consumed inputs gives unbounded production in this relaxation.
                    if (runs == null) row = null;
                    else {
                        if (activated != null && runs.signum() > 0 && row.configurationInputs().isEmpty())
                            activated.add(new SupplySchedule.Source<>(row, runs, start));
                        outputs = row.outputs().entrySet().iterator();
                    }
                }
            } else {
                output(outputs.next());
                if (!outputs.hasNext()) {
                    row = null;
                    outputs = null;
                }
            }
            if (blocked || settled()) return true;
        } while (budget.continueTurn());
        return false;
    }

    private void input(Map.Entry<K, Long> input) {
        budget.charge(1);
        long consumed = input.getValue() - row.configurationInputs().getOrDefault(input.getKey(), 0L);
        if (consumed == 0) return;
        BigInteger bound = limits.upper(input.getKey()).divide(BigInteger.valueOf(consumed));
        runs = runs == null ? bound : runs.min(bound);
    }

    private void output(Map.Entry<K, Long> output) {
        budget.charge(1);
        K key = output.getKey();
        int column = limits.ids.get(key);
        BigInteger bound = runs.multiply(BigInteger.valueOf(output.getValue()));
        if (column == 0) {
            largestOutput = largestOutput.max(bound);
            coproduct |= row.outputs().size() != 1;
        }
        BigInteger previous = limits.produced[column];
        BigInteger total = previous == null ? bound : previous.add(bound);
        retain(previous, total);
        limits.produced[column] = total;
        if (++credited[column] == ports.producers(column) && !external.contains(key))
            publish(column, key, total.add(PlanningInventory.exactAmount(stock, key)));
    }

    private void publish(int column, K key, BigInteger value) {
        if (value.compareTo(goal.apply(key)) < 0) {
            blocked = true;
            return;
        }
        bounded = true;
        if (value != limits.produced[column] && (value.bitLength() < Long.SIZE ||
                value != PlanningInventory.exactAmount(stock, key))) retain(null, value);
        limits.upper[column] = value;
        consumers = ports.consumers(column);
        edge = 0;
    }

    private void retain(BigInteger previous, BigInteger value) {
        if (previous == value) return;
        long bytes = bytes(value) - bytes(previous);
        if (bytes > 0) {
            budget.reserve(bytes);
            numeric += bytes;
        }
    }

    // Magnitudes grow monotonically. Shared zero, one, two and referenced
    // entries in the frozen wide inventory need no order-local copies.
    private static long bytes(BigInteger value) {
        if (value == null || value == BigInteger.ZERO || value == BigInteger.ONE || value == BigInteger.TWO) return 0;
        return ConservationElimination.COEFFICIENT_BYTES + ConservationElimination.extra(value);
    }

    SupplySchedule<K> takeProposal(GraphCompiler<K> compiler, K target, BigInteger amount,
                                   Set<String> excluded, boolean forceCraft) {
        if (!settled() || activated == null || activated.isEmpty()) return null;
        // A finite prefix can feed a terminal whose other producers remain
        // unbounded. This is a candidate, never a proof of capacity.
        var exits = limits.upper[0] != null || limits.produced[0] != null
                ? List.<GraphRecipe<K>>of() : compiler.producers(target);
        if ((long) activated.size() + exits.size() < 2) return null;
        long bytes = 512L + 192L * keys.size() + 400L * ((long) activated.size() + exits.size());
        BigInteger required = forceCraft ? amount.add(PlanningInventory.exactAmount(stock, target)) : amount;
        if (!budget.tryReserveSpare(bytes)) return null;
        try {
            var schedule = new SupplySchedule<>(activated, limits, exits, excluded,
                    stock, target, required, budget, bytes + trace + numeric);
            trace = numeric = 0;
            activated = null;
            return schedule;
        } catch (RuntimeException | Error failure) {
            budget.release(bytes);
            throw failure;
        }
    }

    @Override public void close() {
        budget.release(workspace + trace + numeric);
        workspace = trace = numeric = 0;
        activated = null;
    }
}
