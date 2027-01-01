// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.ExactLinearProgram.Constraint;

/**
 * One sparse symbolic column projection per block. Only right-hand sides
 * involving a live cut variable change when the next tuple arrives.
 */
final class CountInterfaceLayout implements AutoCloseable {
    record Row(Constraint base, List<Map.Entry<Integer, BigInteger>> parameters) {}

    static final class Block {
        final int[] variables;
        final BigInteger[] low, high;
        final List<Row> rows = new ArrayList<>();
        final Set<Integer> parameters = new LinkedHashSet<>();
        private int position;
        long terms, overlays;

        Block(int size) {
            variables = new int[size];
            low = new BigInteger[size];
            high = new BigInteger[size];
        }

        int include(int id, BigInteger min, BigInteger max) {
            variables[position] = id;
            low[position] = min;
            high[position] = max;
            return position++;
        }
    }

    final List<Block> blocks = new ArrayList<>();
    final List<Constraint> interfaceRows = new ArrayList<>();
    int[] cut;
    int removed, largest;
    boolean impossible;
    private final BigInteger[] lower, upper;
    private final List<Constraint> original;
    private final PlanningBudget budget;
    private final BitSet live;
    private CountPrimalGraph graph;
    private CountInterfaceSplit split;
    private CountCutset.Parts components;
    private int[] owner, position;
    private int variable, row, member;
    private Iterator<Map.Entry<Integer, BigInteger>> entries;
    private enum Phase { DOMAIN, GRAPH, SPLIT, BLOCKS, ROUTE, FINISHED }
    private Phase phase = Phase.DOMAIN;

    CountInterfaceLayout(List<Constraint> original, BigInteger[] lower, BigInteger[] upper, BitSet active, PlanningBudget budget) {
        this.original = original;
        this.lower = lower;
        this.upper = upper;
        this.budget = budget;
        live = active == null ? new BitSet() : active;
        if (active != null) variable = lower.length;
    }

    boolean step() {
        do {
            switch (phase) {
                case DOMAIN -> {
                    if (variable == lower.length) {
                        graph = new CountPrimalGraph(original, live, lower.length, null, budget);
                        phase = Phase.GRAPH;
                        break;
                    }
                    budget.charge(1);
                    int v = variable++;
                    if (upper[v] != null && upper[v].compareTo(lower[v]) < 0) {
                        impossible = true;
                        return true;
                    }
                    if (!lower[v].equals(upper[v])) {
                        live.set(v);
                    }
                }
                case GRAPH -> {
                    if (!graph.step()) return false;
                    if (graph.refused || graph.clique) return true;
                    split = new CountInterfaceSplit(graph.edges, live, lower, upper);
                    phase = Phase.SPLIT;
                }
                case SPLIT -> {
                    if (!split.step(budget)) return false;
                    var parts = split.parts;
                    if (parts == null || parts.count < 2) return true;
                    cut = split.cut;
                    removed = split.removed;
                    components = parts;
                    largest = parts.largest;
                    owner = parts.label;
                    split = null;
                    close();
                    position = new int[lower.length];
                    variable = 0;
                    row = 0;
                    phase = Phase.BLOCKS;
                }
                case BLOCKS -> {
                    if (blocks.size() < components.count) {
                        budget.operation(PlanningBudget.Operation.SCAN, 0);
                        blocks.add(new Block(components.sizes[blocks.size()]));
                    } else {
                        int id = live.nextSetBit(variable);
                        if (id < 0) {
                            components = null;
                            phase = Phase.ROUTE;
                            break;
                        }
                        budget.charge(1);
                        variable = id + 1;
                        position[id] = blocks.get(owner[id] - 1).include(id, lower[id], upper[id]);
                    }
                }
                case ROUTE -> route();
                case FINISHED -> { return true; }
            }
        } while (budget.continueTurn());
        return phase == Phase.FINISHED;
    }

    boolean refused() { return graph != null && graph.refused; }

    @Override public void close() {
        if (graph != null) graph.close();
        graph = null;
    }

    private Block destination;
    private ExactLinearProgram.RowBuilder terms;
    private List<Map.Entry<Integer, BigInteger>> parameters;
    private BigInteger bound;

    private void route() {
        if (row == original.size()) {
            phase = Phase.FINISHED;
            return;
        }
        var input = original.get(row);
        if (entries == null) {
            entries = input.terms().entrySet().iterator();
            bound = input.upper();
            member = 0;
        }
        if (entries.hasNext()) {
            budget.charge(1);
            var term = entries.next();
            if (term.getValue().signum() == 0) return;
            int id = term.getKey();
            if (owner[id] != 0) {
                var block = blocks.get(owner[id] - 1);
                if (destination == null) {
                    destination = block;
                    terms = new ExactLinearProgram.RowBuilder();
                } else if (block != destination) throw new IllegalStateException("Coupled interface blocks");
                terms.add(position[id], term.getValue());
            } else if (lower[id].equals(upper[id])) {
                bound = CountPrimalGraph.subtract(bound, term.getValue(), lower[id], budget);
            } else {
                if (parameters == null) parameters = new ArrayList<>();
                parameters.add(term);
            }
        } else if (destination != null && parameters != null && member < parameters.size()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            destination.parameters.add(parameters.get(member++).getKey());
        } else {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            if (destination == null) {
                if (parameters != null) interfaceRows.add(input);
                else if (bound.signum() < 0) {
                    impossible = true;
                    phase = Phase.FINISHED;
                }
            } else {
                var projected = terms.build(bound);
                destination.terms += projected.terms().size();
                if (parameters != null) destination.overlays++;
                destination.rows.add(new Row(projected, parameters == null ? List.of() : parameters));
            }
            entries = null;
            terms = null;
            parameters = null;
            destination = null;
            row++;
        }
    }
}
