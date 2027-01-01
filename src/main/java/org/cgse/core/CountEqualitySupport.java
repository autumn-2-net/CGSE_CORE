// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.IntConsumer;

/** Exact bounded-sum supports borrowed by a private candidate search. */
final class CountEqualitySupport implements AutoCloseable {
    static final int MAX_TERMS = 12;
    private static final int MAX_WIDTH = 15, MAX_RANGE = 2048;
    private static final int STRIDE = (MAX_RANGE >>> 6) + 1;

    /** Borrowed until the next call. All bounds describe the same input box. */
    record Result(int[] variables, BigInteger[] lower, BigInteger[] upper, boolean empty, int[] supports) {}

    private static final class Box {
        final BigInteger[] low, high;
        final int[] masks;
        boolean masked, deferred;
        Result result;

        Box(int size) {
            low = new BigInteger[size];
            high = new BigInteger[size];
            masks = new int[size];
        }
    }

    private static final class Equation {
        final ExactLinearProgram.Constraint row;
        final int[] ids;
        final BigInteger[] coefficients;
        Box previous;

        Equation(ExactLinearProgram.Constraint row) {
            this.row = row;
            ids = row.terms().keySet().stream().mapToInt(Integer::intValue).toArray();
            coefficients = row.terms().values().toArray(BigInteger[]::new);
        }
    }

    private final PlanningBudget budget;
    private Equation[] equations;
    private BigInteger[] anchors;
    private Pairing pairing;
    private Propagation propagation;
    private long memory, calls, changes, failures, expandedCalls;
    private int pairs, expanding;
    private boolean expanded;

    static long workspaceBytes(int variables, int rows, long terms) {
        return 65536L + 512L * terms + 192L * rows + 128L * variables;
    }

    static CountEqualitySupport create(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                       BigInteger[] high, long terms, PlanningBudget budget, Runnable blocked) {
        if (low.length > 512 || rows.size() > 2048 || low.length != high.length || terms > 16384) return null;
        // The owning shape scan already counted every original term. The
        // reservation includes pairing maps, retained boxes, exact endpoints
        // and the single live prefix/suffix computation.
        long bytes = workspaceBytes(low.length, rows.size(), terms);
        if (!budget.tryReserve(bytes)) {
            if (blocked != null) blocked.run();
            return null;
        }
        try {
            return new CountEqualitySupport(rows, low, high, budget, bytes);
        } catch (RuntimeException | Error failure) {
            budget.release(bytes);
            throw failure;
        }
    }

    private CountEqualitySupport(List<ExactLinearProgram.Constraint> rows, BigInteger[] low,
                                 BigInteger[] high, PlanningBudget budget, long bytes) {
        this.budget = budget;
        memory = bytes;
        equations = new Equation[rows.size()];
        anchors = low.clone();
        pairing = new Pairing(rows, high);
    }

    boolean prepare() {
        if (pairing == null) return true;
        do {
            if (pairing.step()) {
                pairing = null;
                if (pairs > 0) {
                    propagation = new Propagation();
                    budget.note("count_equality_support", "pairs=" + pairs + "; variables=" + anchors.length +
                            "; private_candidate_scope");
                }
                return true;
            }
        } while (budget.continueTurn());
        return false;
    }

    boolean paired() { return propagation != null; }

    /** Index the strongest bound per direction before pairing any row.
     * Rows wider than the supported equations can never be their opposite. */
    private final class Pairing {
        private final List<ExactLinearProgram.Constraint> rows;
        private final BigInteger[] high;
        private final Map<Map<Integer, BigInteger>, Integer> known = new HashMap<>();
        private final Map<Integer, BigInteger> opposite = new HashMap<>();
        private Iterator<Map.Entry<Integer, BigInteger>> terms;
        private int indexed, candidate;
        private boolean small, weighted;

        Pairing(List<ExactLinearProgram.Constraint> rows, BigInteger[] high) {
            this.rows = rows;
            this.high = high;
        }

        boolean step() {
            if (indexed < rows.size()) {
                budget.charge(1);
                int id = indexed++;
                var row = rows.get(id);
                if (eligible(row)) {
                    Integer before = known.get(row.terms());
                    if (before == null || row.upper().compareTo(rows.get(before).upper()) < 0)
                        known.put(row.terms(), id);
                }
                return false;
            }
            if (candidate == rows.size()) return true;
            var row = rows.get(candidate);
            budget.charge(1);
            if (terms == null) {
                if (equations[candidate] != null || !eligible(row)) {
                    candidate++;
                    return candidate == rows.size();
                }
                small = row.upper().bitLength() <= 1024;
                weighted = false;
                terms = row.terms().entrySet().iterator();
                opposite.clear();
                return false;
            }
            var term = terms.next();
            int i = term.getKey();
            if (i < 0 || i >= anchors.length || anchors[i] == null || high[i] == null) small = false;
            else {
                var width = high[i].subtract(anchors[i]);
                small &= width.signum() >= 0 && width.compareTo(BigInteger.valueOf(MAX_WIDTH)) <= 0 &&
                        Math.max(anchors[i].bitLength(), high[i].bitLength()) <= 1024 && term.getValue().bitLength() <= 1024;
                weighted |= term.getValue().abs().compareTo(BigInteger.ONE) > 0;
                opposite.put(i, term.getValue().negate());
                if (terms.hasNext()) return false;
            }
            if (small && weighted) {
                Integer reverse = known.get(opposite);
                if (reverse != null && reverse != candidate && row.upper().negate().equals(rows.get(reverse).upper())) {
                    // An opposite row can serve several identical copies.
                    // Keep their single equation and its exact input box.
                    if (equations[reverse] == null) {
                        equations[reverse] = new Equation(row);
                        pairs++;
                    }
                    equations[candidate] = equations[reverse];
                }
            }
            terms = null;
            candidate++;
            return candidate == rows.size();
        }

        private boolean eligible(ExactLinearProgram.Constraint row) {
            int size = row.terms().size();
            return size >= 2 && size <= MAX_TERMS;
        }
    }

    /** Wake both orientations after invalidating all cached short-mode
     * refusals. No propagation may consume a partially expanded table. */
    boolean expandDomains(IntConsumer wake) {
        if (expanded) return true;
        if (propagation.active()) throw new IllegalStateException("Expansion during support propagation");
        do {
            budget.charge(1);
            var equation = equations[expanding];
            if (equation != null) {
                if (equation.previous != null && equation.previous.deferred) equation.previous = null;
                wake.accept(expanding);
            }
            if (++expanding == equations.length) {
                expanded = true;
                budget.note("count_equality_expansion", "bounded_sum_range=" + MAX_RANGE + "; max_terms=" + MAX_TERMS);
                return true;
            }
        } while (budget.continueTurn());
        return false;
    }

    /** Bounds and masks are owned by the current private LCG trail until
     * this request returns true. Appended rows have no precomputed pairing. */
    boolean propagate(int rowId, BigInteger[] low, BigInteger[] high, int[] masks) {
        if (expanding != 0 && !expanded) throw new IllegalStateException("Incomplete domain expansion");
        return propagation.step(rowId, low, high, masks);
    }

    Result result() { return propagation.active() ? null : propagation.result; }

    /** One private worker advances the propagation, including after
     * migration. Equation caches own only their input box and final result. */
    private final class Propagation {
        private enum Phase { LOOKUP, KEY, NORMALIZE, RANGE, CLEAR, PREFIX, SUFFIX, SUPPORT, RESULT, DONE }
        private final long[] prefix = new long[(MAX_TERMS + 1) * STRIDE];
        private final long[] suffix = new long[(MAX_TERMS + 1) * STRIDE];
        private final int[] width = new int[MAX_TERMS], coefficient = new int[MAX_TERMS];
        private final int[] allowed = new int[MAX_TERMS], shifts = new int[MAX_TERMS];
        private final int[] minimum = new int[MAX_TERMS], maximum = new int[MAX_TERMS], supports = new int[MAX_TERMS];
        private final boolean[] negative = new boolean[MAX_TERMS];
        private Phase phase = Phase.DONE;
        private final Box[] scratch = new Box[MAX_TERMS + 1];
        private Box box;
        private int row, n, k, free, rhs, range, words;
        private BigInteger[] low, high;
        private int[] masks;
        private Equation equation;
        private BigInteger target, gcd;
        private boolean changed;
        private Result result;

        boolean active() { return phase != Phase.DONE; }

        boolean step(int id, BigInteger[] low, BigInteger[] high, int[] masks) {
            if (!active()) {
                result = null;
                if (id >= equations.length || equations[id] == null) return true;
                equation = equations[id];
                n = equation.ids.length;
                row = id;
                this.low = low;
                this.high = high;
                this.masks = masks;
                phase = Phase.LOOKUP;
            } else if (row != id || this.low != low || this.high != high || this.masks != masks)
                throw new IllegalStateException("Pending propagation uses different inputs");
            do {
                switch (phase) {
                    case LOOKUP -> {
                        budget.cacheScan();
                        var previous = equation.previous;
                        if (previous == null || previous.masked != (masks != null)) begin();
                        else { k = 0; phase = Phase.KEY; }
                    }
                    case KEY -> compare();
                    case NORMALIZE -> normalize();
                    case RANGE -> scale();
                    case CLEAR -> clear();
                    case PREFIX, SUFFIX -> spread();
                    case SUPPORT -> checkValue();
                    case RESULT -> endpoint();
                    case DONE -> throw new IllegalStateException();
                }
            } while (active() && budget.continueTurn());
            return !active();
        }

        private void compare() {
            budget.cacheScan();
            int i = equation.ids[k];
            var before = equation.previous;
            if (!low[i].equals(before.low[k]) || !high[i].equals(before.high[k]) ||
                    masks != null && masks[i] != before.masks[k]) begin();
            else if (++k == n) complete(before.result);
        }

        private void begin() {
            if (scratch[n] == null) scratch[n] = new Box(n);
            box = scratch[n];
            box.masked = masks != null;
            k = free = 0;
            target = equation.row.upper();
            gcd = BigInteger.ZERO;
            phase = Phase.NORMALIZE;
        }

        private void normalize() {
            budget.charge(1);
            int i = equation.ids[k];
            var a = equation.coefficients[k];
            box.low[k] = low[i];
            box.high[k] = high[i];
            negative[k] = a.signum() < 0;
            target = target.subtract(a.multiply(negative[k] ? box.high[k] : box.low[k]));
            width[k] = box.high[k].subtract(box.low[k]).intValueExact();
            if (box.masked) {
                box.masks[k] = masks[i];
                var offset = box.low[k].subtract(anchors[i]);
                if (offset.signum() < 0 || offset.compareTo(BigInteger.valueOf(MAX_WIDTH)) > 0 ||
                        width[k] < 0 || width[k] + offset.intValue() > MAX_WIDTH) { complete(null); return; }
                shifts[k] = offset.intValue();
                allowed[k] = (box.masks[k] >>> shifts[k]) & ((1 << (width[k] + 1)) - 1);
                if (allowed[k] == 0) { complete(empty()); return; }
            } else allowed[k] = (1 << (width[k] + 1)) - 1;
            if (width[k] > 0 && a.signum() != 0) { gcd = gcd.gcd(a); free++; }
            if (++k < n) return;
            box.deferred = free > 4 && box.masked && !expanded;
            if (free < 2 || free > 4 && !box.masked || box.deferred || gcd.signum() == 0) {
                finish(null);
                return;
            }
            calls++;
            if (target.signum() < 0 || target.mod(gcd).signum() != 0) { finish(empty()); return; }
            target = target.divide(gcd);
            if (target.bitLength() > 30) { finish(null); return; }
            rhs = target.intValue();
            range = k = 0;
            phase = Phase.RANGE;
        }

        private void scale() {
            budget.charge(1);
            var value = width[k] == 0 ? BigInteger.ZERO : equation.coefficients[k].abs().divide(gcd);
            if (value.compareTo(BigInteger.valueOf(MAX_RANGE)) > 0) { finish(null); return; }
            coefficient[k] = value.intValue();
            range += coefficient[k] * width[k];
            if (++k < n) return;
            if (rhs > range) { finish(empty()); return; }
            if (range > MAX_RANGE) { finish(null); return; }
            if (free > 4) expandedCalls++;
            if (rhs > range / 2) {
                rhs = range - rhs;
                for (int i = 0; i < n; i++) negative[i] = !negative[i];
            }
            words = (rhs >>> 6) + 1;
            k = word = 0;
            phase = Phase.CLEAR;
        }

        private int word, pending, whole, offset, from, to, values, remaining, part, value;
        private long lastMask;

        private void clear() {
            int count = (budget.scanBatch(2 * (words - word)) + 1) / 2;
            budget.operations(PlanningBudget.Operation.SCAN, 1, 2 * count);
            int at = k * STRIDE + word;
            Arrays.fill(prefix, at, at + count, 0L);
            Arrays.fill(suffix, at, at + count, 0L);
            word += count;
            if (word < words) return;
            word = 0;
            if (++k <= n) return;
            prefix[0] = 1;
            suffix[n * STRIDE + words - 1] = 1L << (rhs & 63);
            lastMask = -1L >>> (63 - (rhs & 63));
            k = 0;
            phase = Phase.PREFIX;
            beginSpread();
        }

        // Contiguous domains use binary decomposition. Holes keep their
        // literal shifted union. No Cartesian enumeration is introduced.
        private void beginSpread() {
            values = allowed[k];
            if (negative[k]) values = Integer.reverse(values) >>> (31 - width[k]);
            int first = Integer.numberOfTrailingZeros(values), size = Integer.bitCount(values);
            remaining = 0;
            if (size >= 4 && (values >>> first) == (1 << size) - 1) {
                values = 1 << first;
                remaining = size - 1;
                part = 1;
            }
            to = (phase == Phase.PREFIX ? k + 1 : k) * STRIDE;
            pending = 0;
        }

        private void shift(int amount) {
            whole = amount >>> 6;
            offset = amount & 63;
            pending = Math.max(0, words - whole);
        }

        private void spread() {
            boolean forward = phase == Phase.PREFIX;
            if (pending == 0) {
                if (values != 0) {
                    from = (forward ? k : k + 1) * STRIDE;
                    shift(coefficient[k] * Integer.numberOfTrailingZeros(values));
                    values &= values - 1;
                } else {
                    int copies = Math.min(part, remaining);
                    part <<= 1;
                    remaining -= copies;
                    from = to;
                    shift(coefficient[k] * copies);
                }
            }
            if (pending == 0) budget.operation(PlanningBudget.Operation.SCAN, 1);
            else {
                // Charge the word actually read. Traverse against the shift
                // direction so an in-place expansion cannot reuse a new bit.
                budget.charge(1);
                if (forward) {
                    int i = --pending;
                    long bits = prefix[from + i] << offset;
                    if (offset != 0 && i > 0) bits |= prefix[from + i - 1] >>> (64 - offset);
                    prefix[to + i + whole] |= bits;
                } else {
                    int i = words - whole - pending--;
                    suffix[to + i] |= shifted(from, i);
                }
            }
            if (pending != 0 || values != 0 || remaining != 0) return;
            if (forward) {
                prefix[to + words - 1] &= lastMask;
                if (++k == n) {
                    if ((prefix[n * STRIDE + words - 1] & (1L << (rhs & 63))) == 0) {
                        finish(empty());
                        return;
                    }
                    k--;
                    phase = Phase.SUFFIX;
                }
            } else if (--k < 0) {
                phase = Phase.SUPPORT;
                k = 0;
                changed = false;
                beginValues();
                return;
            }
            beginSpread();
        }

        private long shifted(int row, int i) {
            long bits = suffix[row + i + whole] >>> offset;
            if (offset != 0 && i + whole + 1 < words)
                bits |= suffix[row + i + whole + 1] << (64 - offset);
            return bits;
        }

        private void beginValues() {
            minimum[k] = width[k] + 1;
            maximum[k] = -1;
            supports[k] = 0;
            value = pending = 0;
        }

        /** P & (S >>> shift) can stop at the first supporting word. */
        private void checkValue() {
            int raw = negative[k] ? width[k] - value : value;
            if (pending == 0 && (allowed[k] & (1 << raw)) != 0) shift(coefficient[k] * value);
            if (pending == 0) budget.operation(PlanningBudget.Operation.SCAN, 1);
            else {
                budget.charge(1);
                int i = words - whole - pending--;
                if ((prefix[k * STRIDE + i] & shifted((k + 1) * STRIDE, i)) != 0) {
                    minimum[k] = Math.min(minimum[k], raw);
                    maximum[k] = Math.max(maximum[k], raw);
                    supports[k] |= 1 << raw;
                    pending = 0;
                } else if (pending != 0) return;
            }
            if (++value <= width[k]) return;
            if (maximum[k] < 0) { finish(empty()); return; }
            changed |= minimum[k] > 0 || maximum[k] < width[k] || box.masked && supports[k] != allowed[k];
            if (++k < n) { beginValues(); return; }
            if (!changed) { finish(null); return; }
            result = new Result(equation.ids, new BigInteger[n], new BigInteger[n], false, box.masked ? new int[n] : null);
            k = 0;
            phase = Phase.RESULT;
        }

        private void endpoint() {
            budget.charge(1);
            result.lower[k] = box.low[k].add(BigInteger.valueOf(minimum[k]));
            result.upper[k] = box.low[k].add(BigInteger.valueOf(maximum[k]));
            if (box.masked) {
                int span = ((1 << (width[k] + 1)) - 1) << shifts[k];
                result.supports[k] = (box.masks[k] & ~span) | (supports[k] << shifts[k]);
            }
            if (++k == n) {
                changes++;
                finish(result);
            }
        }

        private Result empty() {
            failures++;
            return new Result(equation.ids, null, null, true, null);
        }

        // The paid calculation already owns its exact input box and any
        // derived endpoints. Publication swaps references, never reruns or
        // snapshots the deduction. A refused write preserves the old entry.
        private void finish(Result answer) {
            try {
                if (budget.tryCacheScan(1)) {
                    var spare = equation.previous;
                    box.result = answer;
                    equation.previous = box;
                    if (spare != null) spare.result = null;
                    scratch[n] = spare;
                }
            } catch (PlanningBudget.Exhausted failure) {
                if (failure.limit() != PlanningStatus.Stop.TIMEOUT) throw failure;
                budget.checkCancellation();
            }
            complete(answer);
        }

        private void complete(Result answer) {
            phase = Phase.DONE;
            result = answer;
            equation = null;
            box = null;
            low = high = null;
            masks = null;
            target = gcd = null;
        }
    }

    @Override public void close() {
        if (memory == 0) return;
        budget.note("count_equality_support", "calls=" + calls + "; changes=" + changes + "; empty_boxes=" + failures +
                "; expanded_calls=" + expandedCalls);
        equations = null;
        anchors = null;
        pairing = null;
        propagation = null;
        budget.release(memory);
        memory = 0;
    }
}
