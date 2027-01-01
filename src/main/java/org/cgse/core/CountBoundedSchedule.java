// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * SAT/PB scheduling over the complete horizon of a fixed multiset. Prefix rows
 * encode original input availability, not merely the final state equation.
 * Refusing a horizon/workspace is UNKNOWN; only a complete multiset proof is DEAD.
 */
final class CountBoundedSchedule<K> implements AutoCloseable {

    private final CountScheduleInput<K> model;
    private final BigInteger[] counts;
    private final PlanningBudget budget;
    private final int[] active;
    private int width;
    private List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
    private AnytimeQueue solver;
    private CountCdcl search;
    private PlanStep witness;
    private CountSchedule.Result result;
    private enum Stage { SHAPE, INPUTS, OUTPUTS, RESOURCES, FIRINGS, FREQUENCIES, PREFIXES, SOLVE, REPLAY }
    private Stage stage = Stage.SHAPE;
    private int horizon, cursor;
    private long memory, rowBytes, programBytes, terms, ports, entries;
    private Map<K, Port> byKey = new LinkedHashMap<>();
    private Iterator<Map.Entry<K, Long>> edges;
    private Iterator<Map.Entry<K, Port>> portRows;
    private final Map<K, BigInteger> held = new LinkedHashMap<>();
    private final List<Port> resources = new ArrayList<>();
    private Map<Integer, BigInteger> prefix;
    private int prefixTime;
    private BigInteger[] assignment;
    private int[] used;
    private final List<PlanStep> sequence = new ArrayList<>();

    private static final class Port {
        final BigInteger stock;
        final Map<Integer, BigInteger> debit = new LinkedHashMap<>(), loss = new LinkedHashMap<>();
        BigInteger spent = BigInteger.ZERO;
        long returned;

        Port(BigInteger stock) { this.stock = stock; }

        void input(int column, long in, long out, BigInteger count) {
            debit.put(column, BigInteger.valueOf(in));
            if (in > out) spent = spent.add(count.multiply(BigInteger.valueOf(in - out)));
            returned = Math.max(returned, Math.min(in, out));
        }

        // Before any one firing, at most the other copies' positive losses
        // have been spent. Its own gross debit adds back min(input, output).
        boolean funded() { return stock.compareTo(spent.add(BigInteger.valueOf(returned))) >= 0; }
    }

    CountBoundedSchedule(CountScheduleInput<K> model, BigInteger[] counts, PlanningBudget budget) {
        this.model = model;
        this.budget = budget;
        long descriptor = 4096L + 12L * counts.length;
        if (!CountSchedule.Strategy.BOUNDED.enabled(budget) || !budget.tryReserve(descriptor)) {
            this.counts = null;
            active = null;
            result = CountSchedule.Result.UNKNOWN;
            return;
        }
        memory = descriptor;
        try {
            this.counts = counts.clone();
            active = new int[counts.length];
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private boolean shape() {
        while (cursor < counts.length) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int i = cursor++;
            if (counts[i].signum() != 0) {
                var recipe = model.recipes.get(i);
                if (recipe.batchSensitiveInputs() || counts[i].signum() < 0 ||
                        counts[i].compareTo(BigInteger.valueOf(Integer.MAX_VALUE - horizon)) > 0)
                    return finish(CountSchedule.Result.UNKNOWN);
                horizon += counts[i].intValueExact();
                ports += recipe.inputs().size() + (long) recipe.outputs().size();
                active[width++] = i;
            }
            if (budget.yieldRequested()) return false;
        }
        long variables = (long) horizon * width;
        long rowCount = 2L * horizon + 2L * width;
        if (variables == 0 || variables > Integer.MAX_VALUE || rowCount > Integer.MAX_VALUE ||
                !CountCdcl.supportsShape((int) variables, (int) rowCount, 4L * variables) ||
                ports > (Long.MAX_VALUE - 256L * variables) / 512L) return finish(CountSchedule.Result.UNKNOWN);
        long area = 256L * variables + 512L * ports;
        if (!budget.tryReserve(area)) return finish(CountSchedule.Result.UNKNOWN);
        memory += area;
        entries = 4L * variables;
        return advance(Stage.INPUTS);
    }

    private boolean index(boolean inputs) {
        while (cursor < width) {
            var recipe = model.recipes.get(active[cursor]);
            if (edges == null) edges = (inputs ? recipe.inputs() : recipe.outputs()).entrySet().iterator();
            while (edges.hasNext()) {
                budget.charge(1);
                var edge = edges.next();
                K key = edge.getKey();
                long value = edge.getValue();
                if (inputs && !model.external.contains(key)) {
                    var port = byKey.computeIfAbsent(key, k -> new Port(PlanningInventory.exactAmount(model.stock, k)));
                    long out = recipe.outputs().getOrDefault(key, 0L);
                    port.input(cursor, value, out, counts[active[cursor]]);
                    if (value != out) port.loss.put(cursor, BigInteger.valueOf(value - out));
                } else if (!inputs) {
                    var port = byKey.get(key);
                    if (port != null && !port.debit.containsKey(cursor)) port.loss.put(cursor, BigInteger.valueOf(-value));
                }
                if (budget.yieldRequested()) return false;
            }
            cursor++;
            edges = null;
        }
        if (inputs) return advance(Stage.OUTPUTS);
        portRows = byKey.entrySet().iterator();
        return advance(Stage.RESOURCES);
    }

    private boolean resources() {
        // Every equality appears with both signs. Each net coefficient
        // occurs in exactly the later prefixes, never in its own firing.
        long prior = (long) horizon * (horizon - 1) / 2;
        while (portRows.hasNext()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            var e = portRows.next();
            var port = e.getValue();
            if (port.stock.signum() != 0) held.put(e.getKey(), port.stock);
            if (!port.funded()) {
                resources.add(port);
                if ((long) resources.size() * horizon > Integer.MAX_VALUE) return finish(CountSchedule.Result.UNKNOWN);
                entries += (long) horizon * port.debit.size() + prior * port.loss.size();
            }
            if (budget.yieldRequested()) return false;
        }
        portRows = null;
        byKey = null;
        long rowCount = 2L * horizon + 2L * width + (long) resources.size() * horizon;
        if (rowCount > Integer.MAX_VALUE || !CountCdcl.supportsShape(horizon * width, (int) rowCount, entries) ||
                entries > (Long.MAX_VALUE - rowCount * 128) / 192) return finish(CountSchedule.Result.UNKNOWN);
        long bytes = rowCount * 128 + entries * 192;
        if (!budget.tryReserve(bytes)) return finish(CountSchedule.Result.UNKNOWN);
        memory += bytes;
        rowBytes = bytes;
        return advance(Stage.FIRINGS);
    }

    private boolean advance(Stage next) {
        stage = next;
        cursor = 0;
        return false;
    }

    boolean step() {
        if (result != null) return true;
        budget.checkpoint();
        return switch (stage) {
            case SHAPE -> shape();
            case INPUTS -> index(true);
            case OUTPUTS -> index(false);
            case RESOURCES -> resources();
            case FIRINGS -> equalityRow(true);
            case FREQUENCIES -> equalityRow(false);
            case PREFIXES -> prefixRow();
            case SOLVE -> solve();
            case REPLAY -> replay();
        };
    }

    private boolean equalityRow(boolean firing) {
        if (cursor == (firing ? horizon : width))
            return advance(firing ? Stage.FREQUENCIES : Stage.PREFIXES);
        Map<Integer, BigInteger> values = new LinkedHashMap<>();
        int length = firing ? width : horizon;
        budget.operations(PlanningBudget.Operation.SCAN, 0, length);
        for (int i = 0; i < length; i++)
            values.put(firing ? cursor * width + i : i * width + cursor, BigInteger.ONE);
        equality(values, firing ? BigInteger.ONE : counts[active[cursor]]);
        cursor++;
        return false;
    }

    private boolean prefixRow() {
        if (cursor == resources.size() * horizon) {
            resources.clear();
            solver = new AnytimeQueue(budget);
            solver.add(CountAlgorithm.DOMAINS, CountAlgorithm.DOMAINS.id);
            return advance(Stage.SOLVE);
        }
        int time = cursor / resources.size();
        Port port = resources.get(cursor % resources.size());
        if (prefix == null) prefix = new LinkedHashMap<>();
        if (!port.loss.isEmpty()) while (prefixTime < time) {
            append(prefix, prefixTime++, port.loss);
            if (budget.yieldRequested()) return false;
        }
        append(prefix, time, port.debit);
        add(prefix, port.stock);
        prefix = null;
        prefixTime = 0;
        cursor++;
        return false;
    }

    // The SAT solver owns the compiled Boolean model only. Once it has
    // transferred an assignment, retain no rows or implication graph while
    // checking the original recipe bindings on the physical service.
    private boolean solve() {
        boolean infeasible;
        try (var turn = solver.select().begin()) {
            if (search == null) {
                BigInteger[] low = new BigInteger[horizon * width], high = new BigInteger[low.length];
                Arrays.fill(low, BigInteger.ZERO);
                Arrays.fill(high, BigInteger.ONE);
                search = new CountCdcl(rows, low, high, budget);
                if (turn.yielded()) return false;
            }
            if (!search.step()) return false;
            assignment = search.counts();
            infeasible = search.infeasible();
            search.close();
            search = null;
            solver.finish();
            solver = null;
        }
        rows = null;
        memory -= rowBytes;
        budget.release(rowBytes);
        rowBytes = 0;
        if (assignment == null) return finish(infeasible ? CountSchedule.Result.DEAD : CountSchedule.Result.UNKNOWN);
        used = new int[width];
        return advance(Stage.REPLAY);
    }

    private boolean replay() {
        while (cursor < horizon) {
            int selected = -1;
            budget.operations(PlanningBudget.Operation.SCAN, 0, width);
            for (int r = 0; r < width; r++) if (assignment[cursor * width + r].signum() > 0) {
                if (selected >= 0) throw new IllegalStateException("Multiple firings at one SAT schedule step");
                selected = r;
            }
            if (selected < 0) throw new IllegalStateException("Empty SAT schedule step");
            var recipe = model.recipes.get(active[selected]);
            for (var input : recipe.inputs().entrySet()) {
                budget.charge(1);
                if (!model.external.contains(input.getKey()) &&
                        held.getOrDefault(input.getKey(), BigInteger.ZERO).compareTo(BigInteger.valueOf(input.getValue())) < 0)
                    throw new IllegalStateException("Unavailable SAT schedule input");
            }
            recipe.inputs().forEach((key, value) -> held.merge(key, BigInteger.valueOf(value).negate(), BigInteger::add));
            recipe.outputs().forEach((key, value) -> held.merge(key, BigInteger.valueOf(value), BigInteger::add));
            if (++used[selected] > counts[active[selected]].intValueExact())
                throw new IllegalStateException("SAT schedule changed fixed counts");
            sequence.add(PlanStep.batch(recipe.id(), BigInteger.ONE));
            cursor++;
            if (budget.yieldRequested()) return false;
        }
        // One actual firing per slot and no overdraw imply exact counts,
        // since horizon equals the sum of all requested frequencies.
        witness = new PlanStep.Sequence(sequence);
        programBytes = 128L + 96L * horizon;
        return finish(CountSchedule.Result.WITNESS);
    }

    private void append(Map<Integer, BigInteger> row, int time, Map<Integer, BigInteger> coefficients) {
        int offset = time * width;
        budget.operations(PlanningBudget.Operation.SCAN, 0, coefficients.size());
        for (var e : coefficients.entrySet()) row.put(offset + e.getKey(), e.getValue());
    }

    private void equality(Map<Integer, BigInteger> terms, BigInteger value) {
        add(terms, value);
        Map<Integer, BigInteger> opposite = new LinkedHashMap<>();
        terms.forEach((id, weight) -> opposite.put(id, weight.negate()));
        add(opposite, value.negate());
    }

    private void add(Map<Integer, BigInteger> coefficients, BigInteger value) {
        terms += coefficients.size();
        rows.add(new ExactLinearProgram.Constraint(coefficients, value));
    }

    private boolean finish(CountSchedule.Result outcome) {
        result = outcome;
        budget.note("count_bounded_schedule", outcome + "; complete_multiset_horizon=" + horizon + "; recipes=" + width + "; terms=" + terms);
        return true;
    }

    PlanStep witness() {
        return witness;
    }

    long takeProgram() {
        if (witness == null) throw new IllegalStateException("No bounded schedule program");
        long bytes = programBytes;
        memory -= bytes;
        programBytes = 0;
        return bytes;
    }

    CountSchedule.Result result() {
        return result;
    }

    @Override
    public void close() {
        if (solver != null) { solver.finish(); solver = null; }
        rows = null;
        prefix = null;
        assignment = null;
        byKey = null;
        portRows = null;
        edges = null;
        if (search != null) {
            search.close();
            search = null;
        }
        budget.release(memory);
        memory = 0;
        programBytes = 0;
    }
}
