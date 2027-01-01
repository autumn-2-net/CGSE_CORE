// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * An equality and its derivation stay sparse together. Columns index only
 * coefficients, never the right hand side or the original axiom ids.
 */
final class CountEqualityTable implements AutoCloseable {
    static final class Declined extends RuntimeException {
        Declined() { super(null, null, false, false); }
    }

    static final class Row {
        final TreeMap<Integer, BigInteger> terms = new TreeMap<>();
        final TreeMap<Integer, BigInteger> weights = new TreeMap<>();
        BigInteger rhs;

        BigInteger get(int column) { return terms.getOrDefault(column, BigInteger.ZERO); }
    }

    // Includes the bounded integer, boxed ids and two tree entries for a
    // coefficient. A derivation weight does not require a column index.
    private static final int CELL = 256, WEIGHT = 192;
    private final PlanningBudget budget;
    private final Runnable scan;
    private final Row[] rows;
    private final ArrayList<TreeSet<Integer>> incidence;
    final int[] original;
    private long memory, storage;

    private Iterator<Integer> ids;
    private List<ExactLinearProgram.Constraint> equations;
    private int loading;
    private Iterator<Map.Entry<Integer, BigInteger>> input;

    CountEqualityTable(CountEqualityPairs pairs, PlanningBudget budget, Runnable scan) {
        this.budget = budget;
        this.scan = scan;
        int m = pairs.equations.size(), n = pairs.active.size();
        grow(4096L + 320L * m + 128L * n);
        try {
            original = new int[n];
            incidence = new ArrayList<>(n);
            rows = new Row[m];
            ids = pairs.active.iterator();
            equations = pairs.equations;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    boolean load() {
        if (equations == null) return true;
        if (ids != null) {
            while (ids.hasNext()) {
                scan.run();
                original[incidence.size()] = ids.next();
                incidence.add(new TreeSet<>());
                if (budget.yieldRequested()) return false;
            }
            ids = null;
        }
        while (loading < rows.length) {
            if (input == null) {
                var equation = equations.get(loading);
                rows[loading] = new Row();
                rows[loading].rhs = equation.upper();
                input = equation.terms().entrySet().iterator();
            }
            while (input.hasNext()) {
                scan.run();
                var term = input.next();
                set(loading, Arrays.binarySearch(original, term.getKey()), term.getValue());
                if (budget.yieldRequested()) return false;
            }
            weight(loading, loading, BigInteger.ONE);
            loading++;
            input = null;
        }
        equations = null;
        return true;
    }

    int size() { return rows.length; }
    Row row(int id) { return rows[id]; }
    NavigableSet<Integer> column(int id) { return incidence.get(id); }

    private void grow(long bytes) {
        long next = storage + bytes;
        if (next > memory && !budget.tryReserve(next - memory)) throw new Declined();
        memory = Math.max(next, memory);
        storage = next;
    }

    void set(int r, int c, BigInteger value) {
        var terms = rows[r].terms;
        if (value.signum() == 0) {
            if (terms.remove(c) != null) {
                incidence.get(c).remove(r);
                storage -= CELL;
            }
        } else {
            if (!terms.containsKey(c)) {
                grow(CELL);
                incidence.get(c).add(r);
            }
            terms.put(c, value);
        }
    }

    private void weight(int r, int id, BigInteger value) {
        var weights = rows[r].weights;
        if (value.signum() == 0) {
            if (weights.remove(id) != null) storage -= WEIGHT;
        } else {
            if (!weights.containsKey(id)) grow(WEIGHT);
            weights.put(id, value);
        }
    }

    // Resume one elementary row operation. No caller may select another
    // pivot or emit a proof until both halves have advanced together.
    @FunctionalInterface
    interface Arithmetic {
        BigInteger subtract(BigInteger before, BigInteger factor, BigInteger term);
    }

    private Iterator<Map.Entry<Integer, BigInteger>> cursor;
    private int target, source;
    private BigInteger factor;
    private boolean weights;

    void begin(int target, int source, BigInteger factor) {
        if (cursor != null || source == target) throw new IllegalStateException("Overlapping row operations");
        this.target = target;
        this.source = source;
        this.factor = factor;
        weights = false;
        cursor = rows[source].terms.entrySet().iterator();
    }

    boolean pending() { return cursor != null; }

    boolean advance(Arithmetic arithmetic) {
        var row = rows[target];
        for (;;) {
            if (cursor.hasNext()) {
                var e = cursor.next();
                int j = e.getKey();
                if (weights) weight(target, j, arithmetic.subtract(
                        row.weights.getOrDefault(j, BigInteger.ZERO), factor, e.getValue()));
                else set(target, j, arithmetic.subtract(row.get(j), factor, e.getValue()));
            } else if (!weights) {
                row.rhs = arithmetic.subtract(row.rhs, factor, rows[source].rhs);
                weights = true;
                cursor = rows[source].weights.entrySet().iterator();
            } else {
                cursor = null;
                factor = null;
                return true;
            }
            if (budget.yieldRequested()) return false;
        }
    }

    void swapRows(int a, int b) {
        if (a == b) return;
        for (int c : rows[a].terms.keySet()) {
            scan.run();
            if (!rows[b].terms.containsKey(c)) move(incidence.get(c), a, b);
        }
        for (int c : rows[b].terms.keySet()) {
            scan.run();
            if (!rows[a].terms.containsKey(c)) move(incidence.get(c), b, a);
        }
        var row = rows[a]; rows[a] = rows[b]; rows[b] = row;
    }

    private static void move(Set<Integer> ids, int from, int to) {
        ids.remove(from);
        ids.add(to);
    }

    void swapColumns(int a, int b) {
        if (a == b) return;
        for (int r : column(a)) {
            scan.run();
            var map = rows[r].terms;
            var other = map.put(b, map.remove(a));
            if (other != null) map.put(a, other);
        }
        for (int r : column(b)) {
            if (column(a).contains(r)) continue;
            scan.run();
            var map = rows[r].terms;
            map.put(a, map.remove(b));
        }
        Collections.swap(incidence, a, b);
        int tmp = original[a]; original[a] = original[b]; original[b] = tmp;
    }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
