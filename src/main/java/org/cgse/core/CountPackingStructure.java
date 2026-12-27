// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Immutable analysis of one declared compiler view. Prices only propose exact row combinations.
 * Fixed coordinates are substituted exactly; every omitted row is implied by that same box. */
final class CountPackingStructure implements AutoCloseable {
    private static final int MAX_COLUMNS = 512, MAX_CAPACITIES = 32;
    final long entries;
    final List<ExactLinearProgram.Constraint> rows;
    final BigInteger[] lower, upper;
    final int[] columns, ranks;
    final int[] capacityRows;
    final int demandRow;
    final long[][] matrix;
    final long[] rhs, profit;
    // Null means literal Boolean columns. Other boxes use x = lower + span * z
    // for the LP only. The candidate generator moves by integral units of x.
    final long[] span;
    // Free-column order. A reversed entry decodes as upper - integer amount.
    final boolean[] reversed;
    final long target;
    private final PlanningBudget budget;
    private long memory;

    static CountPackingStructure create(CountModelViews.View view, CountModelViews.Domains domains,
                                   PlanningBudget budget) {
        return new CountPackingAdmission().resolve(view, domains, budget);
    }

    static boolean supports(CountModelViews.View view) {
        return fitsRows(view) && (supportsSize(view.lower().length) || supportsProjection(view));
    }

    static CountPackingStructure compile(CountModelViews.View view, CountModelViews.Domains domains,
                                         PlanningBudget budget, CountPackingAdmission admission) {
        int n = domains.size();
        if (n != view.lower().length) return null;
        // A row violated by the declared zero corner cannot be box-redundant.
        // Besides capacity rows there is one demand and, at most, a separate
        // gross demand implied by the net one. A tightened box may differ.
        if (domains.declaredLower(view) && view.shape().zeroCornerViolations() > MAX_CAPACITIES + 2) return null;
        // The view owns its sparse rows. Keep references, cloned bounds
        // and column maps here. Charge each retained dense row separately,
        // including sparse inputs with only one coefficient per row.
        long bytes = 1024L + 40L * n + 8L * view.rows().size();
        long scratch = 4096L + 96L * n;
        if (!admission.reserve(budget, bytes + scratch, 0)) return null;
        try {
            // This pair of private copies becomes the retained box on success.
            var low = domains.lower(); var high = domains.upper();
            if (high.length != n) return null;
            var ids = new ArrayList<Integer>();
            boolean shifted = false;
            long wide = 0, maxWords = 1;
            for (int i = 0; i < n; i++) {
                budget.check();
                if (low[i] == null || high[i] == null || low[i].signum() < 0 ||
                        low[i].compareTo(high[i]) > 0) return null;
                long limbs = words(high[i].bitLength());
                maxWords = Math.max(maxWords, limbs);
                if (!low[i].equals(high[i])) {
                    wide += 8 * (limbs - 1);
                    shifted |= high[i].compareTo(BigInteger.ONE) > 0;
                    if (ids.size() == MAX_COLUMNS) return null;
                    ids.add(i);
                }
            }
            if (ids.size() < 2) return null;
            // Lifted values may have a large common origin. Reserve only
            // the additional limbs of active coordinates and one row sum.
            long offsetBytes = wide + 48L * (maxWords - 1);
            if (offsetBytes != 0) {
                if (!admission.reserve(budget, offsetBytes, bytes + scratch)) return null;
                bytes += offsetBytes;
            }
            long[] span = shifted ? new long[ids.size()] : null;
            // Prefer the exact engines for boxes small enough to
            // enumerate in a single population epoch. Division avoids
            // overflow and keeps admission independent of the time slice.
            long epoch = CountPackingPopulation.EPOCH;
            if (shifted) for (int j = 0; j < ids.size(); j++) {
                int i = ids.get(j);
                budget.wordOperations(words(high[i].bitLength()), 0);
                var width = high[i].subtract(low[i]);
                if (width.bitLength() > 50) return null;
                span[j] = width.longValueExact();
                epoch /= 1 + span[j];
            }
            if (shifted && epoch != 0) return null;
            int[] map = new int[n]; Arrays.fill(map, -1);
            for (int i = 0; i < ids.size(); i++) map[ids.get(i)] = i;
            var packed = new ArrayList<long[]>();
            var bounds = new ArrayList<Long>();
            var sources = new ArrayList<Integer>();
            Directions directions = null;
            int grossRow = -1;
            long[] gross = null;
            long threshold = 0;
            long rowBytes = 48L + 8L * ids.size();
            long[] vector = null;
            for (int rowId = 0; rowId < view.rows().size(); rowId++) {
                var row = view.rows().get(rowId);
                var bound = row.upper();
                if (words(bound.bitLength()) > maxWords) {
                    long extra = 48L * (words(bound.bitLength()) - maxWords);
                    if (!admission.reserve(budget, extra, bytes + scratch)) return null;
                    scratch += extra;
                    maxWords = words(bound.bitLength());
                }
                if (vector == null) vector = new long[ids.size()];
                else Arrays.fill(vector, 0);
                // At most 512 signed terms, each smaller than 2^50.
                long min = 0, max = 0;
                for (var term : row.terms().entrySet()) {
                    budget.check();
                    int id = term.getKey(), column = map[id];
                    var a = term.getValue();
                    if (a.abs().bitLength() > 45) return null;
                    if (low[id].signum() != 0) {
                        budget.wordOperations(words(Math.max(bound.bitLength(), low[id].bitLength())), 0);
                        bound = bound.subtract(a.multiply(low[id]));
                    }
                    if (column < 0) continue;
                    if (span != null) {
                        budget.operation(PlanningBudget.Operation.INTEGER, a.bitLength());
                        a = a.multiply(BigInteger.valueOf(span[column]));
                        if (a.abs().bitLength() > 50) return null;
                    }
                    long coefficient = vector[column] = a.longValueExact();
                    if (coefficient > 0) max += coefficient;
                    else min += coefficient;
                }
                if (bound.compareTo(BigInteger.valueOf(max)) >= 0) continue;
                if (max - min >= 1L << 50 || bound.compareTo(BigInteger.valueOf(min)) < 0) return null;
                if (!admission.reserve(budget, rowBytes, bytes + scratch)) return null;
                bytes += rowBytes;
                // A forced-production view can contain a gross demand in
                // addition to the net production constraint. Keep it aside
                // until all signs are known, regardless of row order.
                if (max == 0 && gross == null) {
                    gross = vector;
                    budget.wordOperations(gross.length, gross.length);
                    for (int i = 0; i < gross.length; i++) gross[i] = -gross[i];
                    grossRow = rowId;
                    threshold = -bound.longValueExact();
                    vector = null;
                    continue;
                }
                if (packed.size() == MAX_CAPACITIES + 1) return null;
                if (directions == null && min < 0) {
                    long extra = 768L + 24L * ids.size();
                    if (!admission.reserve(budget, extra, bytes + scratch)) return null;
                    scratch += extra;
                    directions = new Directions(ids.size());
                    for (int r = 0; r < packed.size(); r++)
                        if (!directions.add(r, packed.get(r), bounds, budget)) return null;
                }
                bounds.add(bound.longValueExact());
                if (directions != null && !directions.add(packed.size(), vector, bounds, budget)) return null;
                sources.add(rowId);
                packed.add(vector);
                vector = null;
            }
            boolean[] reversed = null;
            if (directions != null) {
                if (gross != null && !directions.implies(packed, gross, threshold, budget)) {
                    if (packed.size() == MAX_CAPACITIES + 1) return null;
                    budget.wordOperations(gross.length, gross.length);
                    for (int i = 0; i < gross.length; i++) gross[i] = -gross[i];
                    bounds.add(-threshold);
                    if (!directions.add(packed.size(), gross, bounds, budget)) return null;
                    sources.add(grossRow);
                    packed.add(gross);
                }
                int demand = directions.demand(budget);
                if (demand < 0) return null;
                reversed = directions.reversed(demand, budget);
                gross = packed.remove(demand);
                grossRow = sources.remove(demand);
                threshold = directions.target[demand];
                bounds.remove(demand);
                // Complemented coordinates, even Boolean ones, belong
                // only to the candidate path with an explicit inverse.
                if (span == null) {
                    span = new long[ids.size()];
                    Arrays.fill(span, 1);
                    for (int j = 0; j < span.length; j++) epoch /= 2;
                    if (epoch != 0) return null;
                }
            }
            if (gross == null || packed.isEmpty() || packed.size() > MAX_CAPACITIES) return null;
            var result = new CountPackingStructure(view.rows(), low, high,
                    ids.stream().mapToInt(Integer::intValue).toArray(), packed.toArray(long[][]::new),
                    bounds.stream().mapToLong(Long::longValue).toArray(), gross, threshold,
                    sources.stream().mapToInt(Integer::intValue).toArray(), grossRow, span, reversed, budget, bytes, view.shape().terms());
            bytes = 0;
            return result;
        } finally { budget.release(bytes + scratch); }
    }

    private static int words(int bits) {
        return (int) Math.max(1, (bits + 63L) / 64);
    }

    /** At most 32 resources plus one demand. For each column, the demand
     * must be a singleton sign on mixed incidences and cannot be one of
     * multiple incidences of the same sign. No sign pattern is enumerated. */
    private static final class Directions {
        final long[] positive, negative, target = new long[MAX_CAPACITIES + 1];
        long possible = -1L;
        int source = -1;
        long sourceBound;

        Directions(int n) { positive = new long[n]; negative = new long[n]; }

        boolean add(int r, long[] row, List<Long> bounds, PlanningBudget budget) {
            long mask = 1L << r, min = 0, max = 0;
            budget.wordOperations(3 * row.length, row.length);
            for (int i = 0; i < row.length; i++) {
                long a = row[i];
                if (a == 0) continue;
                if (a < 0) { min += a; row[i] = -a; negative[i] |= mask; }
                else { max += a; positive[i] |= mask; }
                long p = positive[i], n = negative[i];
                if (p != 0 && n != 0) possible &= singleton(p) | singleton(n);
                else if (singleton(p | n) == 0) possible &= ~(p | n);
                if (possible == 0) return false;
            }
            long rhs = bounds.get(r);
            if (rhs < min || rhs >= max) return false;
            if (max > 0 && rhs < sourceBound) {
                source = r;
                sourceBound = rhs;
            }
            // The absolute row sum fits in 50 bits by the caller's check.
            bounds.set(r, rhs - min);
            target[r] = max - rhs;
            return true;
        }

        private static long singleton(long x) { return (x & (x - 1)) == 0 ? x : 0; }

        /** Try just one signed source a*z <= b on 0 <= z <= 1.
         * For -p*z <= -t require b + sum(max(-p-a,0)) <= -t.
         * This includes a net production target covering its gross output.
         * All source rows remain in accepts() and in the proof coordinates. */
        boolean implies(List<long[]> rows, long[] p, long t, PlanningBudget budget) {
            if (source < 0 || sourceBound > -t) return false;
            long room = -t - sourceBound, bit = 1L << source;
            long[] magnitude = rows.get(source);
            budget.wordOperations(2 * p.length, p.length);
            for (int i = 0; i < p.length; i++) {
                if ((negative[i] & bit) != 0 && magnitude[i] > p[i]) {
                    room -= magnitude[i] - p[i];
                    if (room < 0) return false;
                }
            }
            return true;
        }

        int demand(PlanningBudget budget) {
            // Require an actual negative capacity / positive demand incidence.
            long inverted = 0;
            budget.wordOperations(positive.length, positive.length);
            for (int i = 0; i < positive.length; i++)
                if (negative[i] != 0) inverted |= positive[i];
            long valid = possible & inverted;
            return valid == 0 ? -1 : Long.numberOfTrailingZeros(valid);
        }

        boolean[] reversed(int d, PlanningBudget budget) {
            var reverse = new boolean[positive.length];
            long bit = 1L << d;
            budget.wordOperations(2 * reverse.length, reverse.length);
            for (int j = 0; j < reverse.length; j++)
                reverse[j] = (positive[j] & bit) != 0 || (negative[j] & ~bit) != 0;
            return reverse;
        }
    }

    private CountPackingStructure(List<ExactLinearProgram.Constraint> rows, BigInteger[] lower, BigInteger[] upper,
                                  int[] columns, long[][] matrix, long[] rhs, long[] profit, long target,
                                  int[] capacityRows, int demandRow, long[] span, boolean[] reversed,
                                  PlanningBudget budget, long bytes, long entries) {
        this.entries = entries;
        this.rows = List.copyOf(rows); this.lower = lower; this.upper = upper;
        this.columns = columns; this.matrix = matrix; this.rhs = rhs; this.profit = profit; this.target = target;
        this.span = span;
        this.reversed = reversed;
        this.capacityRows = capacityRows; this.demandRow = demandRow;
        this.budget = budget; memory = bytes;
        ranks = rankColumns();
    }

    private static boolean fitsRows(CountModelViews.View view) {
        return view.rows().size() <= 2048 && view.shape().terms() <= 32768;
    }

    // Keep the raw indexing limits. The dense packing matrix contains
    // only free columns. Recheck its actual width while constructing it.
    static boolean supportsProjection(CountModelViews.View view) {
        int n = view.lower().length, free = view.shape().unfixed();
        return n > MAX_COLUMNS && free >= 2 && free <= MAX_COLUMNS && fitsRows(view) &&
                CountModelViews.representable(n, view.rows().size(), view.shape().terms());
    }

    static boolean supportsSize(int choices) {
        return choices >= 64 && choices <= MAX_COLUMNS;
    }

    static long priceWeight(double price) {
        return price > 0 && Double.isFinite(price) && price * 65536 <= 1e12 ? Math.round(price * 65536) : 0;
    }

    /** Prices choose nonnegative integer multipliers, never the validity of the
     * result. Reconstruct from unshifted original rows so fixed coordinates and
     * declared domains cannot become hidden premises of a shared explanation. */
    CountLpLearning.Cut explain(double[] prices) {
        if (prices.length != capacityRows.length) throw new IllegalArgumentException("Capacity price count");
        var parents = new TreeMap<Integer, BigInteger>();
        parents.put(demandRow, BigInteger.valueOf(65536));
        for (int r = 0; r < prices.length; r++) {
            long weight = priceWeight(prices[r]);
            if (weight != 0) parents.put(capacityRows[r], BigInteger.valueOf(weight));
        }
        var terms = new TreeMap<Integer, BigInteger>(); var bound = BigInteger.ZERO;
        for (var parent : parents.entrySet()) {
            var row = rows.get(parent.getKey()); var weight = parent.getValue();
            budget.check(); bound = bound.add(row.upper().multiply(weight));
            for (var term : row.terms().entrySet()) {
                budget.operation(PlanningBudget.Operation.INTEGER, Math.max(term.getValue().bitLength(), weight.bitLength()));
                terms.merge(term.getKey(), term.getValue().multiply(weight), BigInteger::add);
            }
        }
        terms.values().removeIf(value -> value.signum() == 0);
        var gcd = BigInteger.ZERO;
        for (var a : terms.values()) { budget.check(); gcd = gcd.gcd(a); }
        var divisor = gcd.signum() == 0 ? BigInteger.ONE : gcd;
        terms.replaceAll((id, a) -> { budget.check(); return a.divide(divisor); });
        var qr = bound.divideAndRemainder(divisor);
        var upper = qr[1].signum() < 0 ? qr[0].subtract(BigInteger.ONE) : qr[0];
        return new CountLpLearning.Cut(new ExactLinearProgram.Constraint(terms, upper), parents, divisor);
    }

    /** Recompute against unscaled exact rows and the full original box,
     * including constants omitted from the LP and from the chromosome. */
    boolean accepts(BigInteger[] candidate) {
        if (candidate.length != lower.length) return false;
        for (int i = 0; i < candidate.length; i++) {
            budget.check();
            if (candidate[i].compareTo(lower[i]) < 0 || candidate[i].compareTo(upper[i]) > 0) return false;
        }
        for (var row : rows) {
            var sum = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) {
                var x = candidate[term.getKey()];
                budget.wordOperations(words(Math.max(sum.bitLength(), x.bitLength())), 0);
                sum = sum.add(term.getValue().multiply(x));
            }
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private int[] rankColumns() {
        int n = columns.length, m = matrix.length;
        // Store the order of the rows, not a second copy of the
        // (capacity, coefficient) pairs for every column.
        var signatures = new byte[n][m];
        for (int i = 0; i < n; i++) {
            final int column = i;
            var order = new Integer[m]; for (int r = 0; r < m; r++) order[r] = r;
            Arrays.sort(order, (a, b) -> {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                int compared = Long.compare(rhs[a], rhs[b]);
                return compared != 0 ? compared : Long.compare(matrix[a][column], matrix[b][column]);
            });
            budget.wordOperations(0, m);
            for (int r = 0; r < m; r++) signatures[i][r] = order[r].byteValue();
        }
        var order = new Integer[n]; for (int i = 0; i < n; i++) order[i] = i;
        Arrays.sort(order, (a, b) -> {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int compared = Long.compare(profit[b], profit[a]);
            if (compared != 0) return compared;
            for (int j = 0; j < m; j++) {
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                int l = signatures[a][j], r = signatures[b][j];
                compared = Long.compare(rhs[l], rhs[r]);
                if (compared != 0) return compared;
                budget.operation(PlanningBudget.Operation.SCAN, 0);
                compared = Long.compare(matrix[l][a], matrix[r][b]);
                if (compared != 0) return compared;
            }
            return 0;
        });
        var ranks = new int[n]; for (int i = 0; i < n; i++) ranks[order[i]] = i;
        return ranks;
    }

    @Override public void close() { budget.release(memory); memory = 0; }
}
