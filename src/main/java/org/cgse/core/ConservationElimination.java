// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.PlanningBudget.Operation.*;

/**
 * Fraction-free nullspace over recipe deltas. A bucket contains exactly
 * the rows led by that material. Natural column order preserves the free
 * coordinates. Within a column the sparsest pivot limits possible fill.
 * After a pivot is fixed only reverse dependencies survive for substitution.
 */
final class ConservationElimination implements AutoCloseable {
    private static final BigInteger NEGATIVE_ONE = BigInteger.ONE.negate();
    static final long COEFFICIENT_BYTES = 64;
    // Tree node, boxed key and scalar. A frozen edge needs no boxed key.
    private static final long ROW = 96, CELL = 72 + COEFFICIENT_BYTES, EDGE = 40 + COEFFICIENT_BYTES;
    private static final long ACCUMULATOR = CELL + 32;

    private static final class Row {
        final TreeMap<Integer, BigInteger> values = new TreeMap<>();
        int units;
        Row next;
    }
    private record Edge(int pivot, BigInteger weight, Edge next) {}
    private record Scaled(BigInteger value, BigInteger scale) {}

    private final int columns;
    private final PlanningBudget budget;
    private Row[] buckets;
    private BigInteger[] diagonal;
    private Edge[] incoming;
    private final List<ConservationRay> basis = new ArrayList<>();
    private long live, memory, retained;
    private boolean declined, done;

    private Row building, pivot, reducing;
    private int column;
    private Iterator<Map.Entry<Integer, BigInteger>> terms;
    private BigInteger multiplier, factor, gcd, common;
    private enum Phase { PIVOT, PICK, MERGE, GCD, NORMALIZE, LINK, FREE, BACK, EMIT }
    private Phase phase = Phase.PIVOT;

    private int free, current;
    private Edge edge;
    private BigInteger scale, value;
    private final TreeMap<Integer, Scaled> support = new TreeMap<>();
    private Iterator<Map.Entry<Integer, Scaled>> output;
    private ConservationRay.Builder vector;

    ConservationElimination(int columns, PlanningBudget budget) {
        this.columns = columns;
        this.budget = budget;
        if (resize(shell(columns))) {
            buckets = new Row[columns];
            diagonal = new BigInteger[columns];
            incoming = new Edge[columns];
        }
    }

    private static long shell(int columns) { return 512L + 24L * columns; }
    static long estimate(int columns, int rows, long ports) {
        long fixed = shell(columns) + ROW * rows;
        return ports > (Long.MAX_VALUE - fixed) / CELL ? Long.MAX_VALUE : fixed + CELL * ports;
    }

    static long extra(BigInteger value) { return 8L * (value.bitLength() / 64); }

    private boolean resize(long delta) {
        if (declined) return false;
        long next = live + delta;
        if (next < 0) throw new IllegalStateException("Conservation storage underflow");
        if (next > memory && !budget.tryReserveSpare(next - memory)) {
            declined = true;
            return false;
        }
        memory = Math.max(next, memory);
        live = next;
        return true;
    }

    /** Inputs and outputs can name the same port. Store its net delta once. */
    boolean add(int key, BigInteger weight) {
        if (declined || weight.signum() == 0) return !declined;
        if (building == null) {
            if (!resize(ROW)) return false;
            building = new Row();
        }
        if (building.values.containsKey(key)) return true;
        if (!resize(CELL + extra(weight))) return false;
        building.values.put(key, weight);
        building.units += unit(weight);
        return true;
    }

    void endRow() {
        if (building != null) insert(building);
        building = null;
    }

    private void insert(Row row) {
        if (row.values.isEmpty()) {
            resize(-ROW);
            return;
        }
        int key = row.values.firstKey();
        var head = buckets[key];
        if (head == null || row.values.size() < head.values.size() ||
                row.values.size() == head.values.size() &&
                row.values.firstEntry().getValue().bitLength() < head.values.firstEntry().getValue().bitLength()) {
            row.next = head;
            buckets[key] = row;
        } else {
            row.next = head.next;
            head.next = row;
        }
    }

    boolean step() {
        if (done) return true;
        do {
            if (declined) return done = true;
            switch (phase) {
                case PIVOT -> {
                    if (column == columns) { phase = Phase.FREE; break; }
                    budget.operation(SCAN, 0);
                    pivot = buckets[column];
                    if (pivot == null) { column++; break; }
                    buckets[column] = pivot.next;
                    pivot.next = null;
                    diagonal[column] = pivot.values.firstEntry().getValue();
                    phase = Phase.PICK;
                }
                case PICK -> pick();
                case GCD, NORMALIZE -> transform();
                case MERGE -> merge();
                case LINK -> link();
                case FREE -> startVector();
                case BACK -> back();
                case EMIT -> emit();
            }
        } while (!done && budget.continueTurn());
        return done;
    }

    List<ConservationRay> basis() {
        if (!done) throw new IllegalStateException("Incomplete conservation basis");
        return declined ? null : basis;
    }

    private void pick() {
        reducing = buckets[column];
        if (reducing == null) {
            terms = pivot.values.entrySet().iterator();
            phase = Phase.LINK;
            return;
        }
        buckets[column] = reducing.next;
        reducing.next = null;
        var lead = reducing.values.firstEntry().getValue();
        var divisor = diagonal[column];
        budget.operation(INTEGER, Math.max(lead.bitLength(), divisor.bitLength()));
        // The leading terms cancel exactly. Neither the product nor its
        // negation needs to be materialized, even across a slice boundary.
        reducing.values.remove(column);
        reducing.units -= unit(lead);
        resize(-CELL - extra(lead));
        if (pivot.values.size() == 1) {
            insert(reducing);
            reducing = null;
            return;
        }
        // Make the pivot positive algebraically. A -1 pivot would otherwise
        // negate every non-incident coefficient on every reduction.
        var positive = divisor.abs();
        var common = CheckedAmounts.gcd(positive, lead);
        multiplier = CheckedAmounts.quotient(positive, common);
        factor = CheckedAmounts.quotient(divisor.signum() < 0 ? lead.negate() : lead, common);
        gcd = BigInteger.ZERO;
        beginMerge();
    }

    private static int unit(BigInteger x) {
        return x.equals(BigInteger.ONE) || x.equals(NEGATIVE_ONE) ? 1 : 0;
    }

    private void beginMerge() {
        terms = pivot.values.entrySet().iterator();
        terms.next(); // The shared leading column was removed in pick().
        phase = Phase.MERGE;
    }

    private void reinsert() {
        insert(reducing);
        reducing = null;
        terms = null;
        factor = multiplier = gcd = common = null;
        phase = Phase.PICK;
    }

    private void include(BigInteger value) {
        if (gcd.equals(BigInteger.ONE)) return;
        if (gcd.signum() == 0) gcd = value.abs();
        else {
            budget.operation(INTEGER, Math.max(gcd.bitLength(), value.bitLength()));
            gcd = CheckedAmounts.gcd(gcd, value);
        }
    }

    // Let U be the new coefficients in the pivot support, V the
    // untouched coefficients, m the pending scale. For a = gcd(U, m)
    // the primitive divisor is a * gcd(U/a, V). Fold only V into the
    // residual gcd, avoiding both large temporary products and a pass.
    private void content() {
        if (reducing.values.isEmpty()) {
            reinsert();
            return;
        }
        budget.operation(INTEGER, Math.max(multiplier.bitLength(), gcd.bitLength()));
        // A stored unit is either in U or in unscaled V. In both cases
        // the residual gcd is one, though the factor a may exceed one.
        common = multiplier.equals(BigInteger.ONE) ? BigInteger.ONE : CheckedAmounts.gcd(gcd, multiplier);
        gcd = reducing.units != 0 ? BigInteger.ONE : CheckedAmounts.quotient(gcd, common);
        multiplier = CheckedAmounts.quotient(multiplier, common);
        terms = reducing.values.entrySet().iterator();
        phase = Phase.GCD;
    }

    private void transform() {
        if (phase == Phase.GCD) {
            if (!gcd.equals(BigInteger.ONE) && terms.hasNext()) {
                budget.operation(SCAN, 0);
                var term = terms.next();
                if (!pivot.values.containsKey(term.getKey())) include(term.getValue());
                return;
            }
            if (common.equals(BigInteger.ONE) && multiplier.equals(BigInteger.ONE) && gcd.equals(BigInteger.ONE)) {
                reinsert();
                return;
            }
            budget.operation(INTEGER, Math.max(common.bitLength(), gcd.bitLength()));
            common = CheckedAmounts.product(common, gcd);
            terms = reducing.values.entrySet().iterator();
            phase = Phase.NORMALIZE;
        }
        if (!terms.hasNext()) {
            reinsert();
            return;
        }
        var term = terms.next();
        var old = term.getValue();
        budget.operation(SCAN, 0);
        boolean changed = pivot.values.containsKey(term.getKey());
        var divisor = changed ? common : gcd;
        var next = old;
        if (!divisor.equals(BigInteger.ONE)) {
            budget.operation(INTEGER, Math.max(old.bitLength(), divisor.bitLength()));
            next = CheckedAmounts.quotient(old, divisor);
        }
        if (!changed && !multiplier.equals(BigInteger.ONE)) {
            budget.operation(INTEGER, Math.max(next.bitLength(), multiplier.bitLength()));
            next = CheckedAmounts.product(next, multiplier);
        }
        if (next != old && resize(extra(next) - extra(old))) {
            reducing.units += unit(next) - unit(old);
            term.setValue(next);
        }
    }

    private void merge() {
        if (!terms.hasNext()) {
            content();
            return;
        }
        var term = terms.next();
        int key = term.getKey();
        var old = reducing.values.getOrDefault(key, BigInteger.ZERO);
        budget.operation(INTEGER, Math.max(old.bitLength(), Math.max(factor.bitLength(), term.getValue().bitLength())));
        var scaled = old;
        if (old.signum() != 0 && !multiplier.equals(BigInteger.ONE)) {
            budget.operation(INTEGER, Math.max(old.bitLength(), multiplier.bitLength()));
            scaled = CheckedAmounts.product(old, multiplier);
        }
        var next = factor.equals(BigInteger.ONE) ? scaled.subtract(term.getValue()) :
                factor.equals(NEGATIVE_ONE) ? scaled.add(term.getValue()) :
                        scaled.subtract(CheckedAmounts.product(term.getValue(), factor));
        reducing.units += unit(next) - unit(old);
        if (next.signum() == 0) {
            reducing.values.remove(key);
            resize(-CELL - extra(old));
        } else if (resize((old.signum() == 0 ? CELL : 0) + extra(next) - extra(old))) {
            reducing.values.put(key, next);
            include(next);
        }
    }

    private void link() {
        if (!terms.hasNext()) {
            terms = null;
            pivot = null;
            resize(-ROW);
            column++;
            phase = Phase.PIVOT;
            return;
        }
        budget.operation(SCAN, 0);
        var term = terms.next();
        int key = term.getKey();
        if (key != column) {
            if (!resize(EDGE)) return;
            incoming[key] = new Edge(column, term.getValue(), incoming[key]);
        }
        terms.remove();
        // Coefficients stay live in the diagonal or the reverse index.
        resize(-CELL + (key == column ? COEFFICIENT_BYTES : 0));
    }

    private void startVector() {
        if (free == columns) {
            // Validation and cache admission only need the sealed rays.
            buckets = null;
            diagonal = null;
            incoming = null;
            budget.release(memory - retained);
            live = memory = retained;
            done = true;
            return;
        }
        budget.operation(SCAN, 0);
        int key = free++;
        if (diagonal[key] != null || !resize(ACCUMULATOR)) return;
        current = key;
        value = scale = BigInteger.ONE;
        support.put(key, new Scaled(value, scale));
        edge = incoming[key];
        phase = Phase.BACK;
    }

    // Every value is stored at its insertion scale. The current scale
    // is a multiple of all earlier ones, so a pivot only rescales entries
    // that it actually reads. Each edge goes to a strictly smaller index.
    private BigInteger scaled(Scaled cell) {
        if (cell == null) return BigInteger.ZERO;
        if (scale == cell.scale) return cell.value;
        budget.operation(INTEGER, Math.max(scale.bitLength(), cell.value.bitLength()));
        return CheckedAmounts.product(cell.value, CheckedAmounts.quotient(scale, cell.scale));
    }

    private void back() {
        if (edge != null) {
            var old = support.get(edge.pivot);
            var before = scaled(old);
            budget.operation(INTEGER, Math.max(before.bitLength(), Math.max(value.bitLength(), edge.weight.bitLength())));
            var next = before.add(CheckedAmounts.product(edge.weight, value));
            if (next.signum() == 0) {
                support.remove(edge.pivot);
                resize(-ACCUMULATOR - extra(old.value));
            } else if (resize(extra(next) + (old == null ? ACCUMULATOR : -extra(old.value)))) {
                support.put(edge.pivot, new Scaled(next, scale));
            }
            edge = edge.next;
            return;
        }
        var next = support.lowerEntry(current);
        if (next == null) {
            long bytes = ConservationRay.bytes(columns, support.size()) + 16L;
            if (!resize(bytes)) return;
            retained += bytes;
            vector = new ConservationRay.Builder(columns, support.size());
            output = support.entrySet().iterator();
            phase = Phase.EMIT;
            return;
        }
        current = next.getKey();
        var sum = scaled(next.getValue());
        var divisor = diagonal[current];
        budget.operation(INTEGER, Math.max(sum.bitLength(), divisor.bitLength()));
        var positive = divisor.abs();
        var common = CheckedAmounts.gcd(positive, sum);
        var multiple = CheckedAmounts.quotient(positive, common);
        if (!multiple.equals(BigInteger.ONE)) {
            budget.operation(INTEGER, Math.max(scale.bitLength(), multiple.bitLength()));
            scale = CheckedAmounts.product(scale, multiple);
            if (!resize(COEFFICIENT_BYTES + extra(scale))) return;
            scaleBytes += COEFFICIENT_BYTES + extra(scale);
        }
        value = CheckedAmounts.quotient(sum, common);
        if (divisor.signum() > 0) value = value.negate();
        if (!resize(extra(value) - extra(next.getValue().value))) return;
        support.put(current, new Scaled(value, scale));
        edge = incoming[current];
    }

    private long scaleBytes;

    private void emit() {
        if (!output.hasNext()) {
            basis.add(vector.finish());
            vector = null;
            output = null;
            scale = value = null;
            resize(-scaleBytes);
            scaleBytes = 0;
            phase = Phase.FREE;
            return;
        }
        budget.operation(SCAN, 0);
        var term = output.next();
        var coefficient = scaled(term.getValue());
        long bytes = COEFFICIENT_BYTES + extra(coefficient);
        if (!resize(bytes)) return;
        retained += bytes;
        vector.append(term.getKey(), coefficient);
        resize(-ACCUMULATOR - extra(term.getValue().value));
        output.remove();
    }

    @Override public void close() {
        budget.release(memory);
        memory = 0;
    }
}
