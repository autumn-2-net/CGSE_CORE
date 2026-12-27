// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;
import org.cgse.core.CountNumericRelaxation.Result;

/**
 * Sparse revised simplex for maximising c'x over Ax <= b, x >= 0.
 * Initial slacks admit dual simplex when c <= 0. Otherwise use zero
 * costs until primal feasibility, then switch to the actual objective.
 * An unchanged matrix admits RHS reoptimisation and new inequalities
 * admit a bordered basis. No state crosses a request or budget owner.
 *
 * Floating points, prices and separating directions are hints only.
 * A caller must recheck in the original model before publishing.
 * The per-call quantum yields between pivots. The hard grant, including
 * all matrix/factor work, can interrupt a pivot and discards that state.
 */
final class CountSparseRelaxation implements AutoCloseable {
    private static final double EPS = 1e-9;
    private static final class Stop extends RuntimeException {
        Stop() { super(null, null, false, false); }
    }

    // Same scalar kernel units as CountNumericRelaxation.
    private static final int OPS = 16;
    private final boolean borrowed;

    CountSparseRelaxation() { this(false); }
    /** A prepared owner may lend immutable row and cost arrays until close. */
    CountSparseRelaxation(boolean borrowed) { this.borrowed = borrowed; }

    private PlanningBudget budget;
    private long held, ticks, charged, maximumTicks;
    private int pivots, leavingId = -1;
    int[] basic() { return basic; }
    int leaving() { return leavingId; }
    private boolean pending, warm;
    private int n, m, total;
    private List<Constraint> rows;
    private BigInteger[] costs;
    private int[] start, index, colStart, rowIndex;
    private double[] value, colValue, scale, rhs;
    private double costScale;
    private int[] basic, position;
    private double[] x, price;
    private Vector d, w, alpha;
    private final ArrayList<Eta> factors = new ArrayList<>();
    // Row IDs do not change when their basic variable pivots. Maintain
    // the most violated basic over the changed rows only.
    private int[] violations, heapIndex;
    private int violationCount;
    private boolean artificial;

    boolean warm() { return warm; }
    boolean pending() { return pending; }

    Result solve(int variables, List<Constraint> model, BigInteger[] c, PlanningBudget account,
                 long limit, long quantum) {
        if (budget != account) {
            close();
            budget = account;
        }
        if (leavingId >= 0) close();
        ticks = charged = pivots = 0;
        long allowance = Math.min(limit, account.remainingWork());
        maximumTicks = Math.max(0, Math.min((Long.MAX_VALUE - OPS) / OPS, allowance)) * OPS;
        try {
            try {
                budget.checkpoint();
                if (variables < 1 || variables != c.length || quantum <= 0 || allowance <= 0 ||
                        (long) variables + model.size() >= Integer.MAX_VALUE)
                    throw new Stop();
                boolean same = rows != null && compatible(variables, model, c);
                boolean continuation = pending && same;
            if (!continuation) {
                if (!same) {
                    close();
                    initialize(variables, model, c);
                } else {
                    warm = true;
                    update(model);
                }
                pending = true;
            }
            while (true) {
                    if (units() >= allowance) throw new Stop();
                    // Rechecking an unowned model can cost a whole visit.
                // On resume make one step before yielding again. The
                // cumulative cap remains active inside every operation.
                if (units() >= quantum && !continuation) return null;
                continuation = false;
                    int leaving = choose();
                    if (leaving >= 0) {
                        int r = position[leaving];
                        productRow(r);
                        int entering = select();
                        if (entering < 0) { leavingId = leaving; return ray(); }
                        column(entering);
                        pivot(r, entering, -1);
                        continue;
                    }
                    if (artificial) {
                        artificial = false;
                        recomputePrices();
                    }
                    int entering = improving();
                    if (entering < 0) return optimum();
                    column(entering);
                    int r = ratioTest();
                    if (r < 0) throw new Stop();
                    productRow(r);
                    pivot(r, entering, 1);
                }
            } finally {
                flush();
            }
        } catch (Stop stopped) {
            close();
            return null;
        } catch (RuntimeException | Error failure) {
            close();
            throw failure;
        }
    }

    private boolean compatible(int variables, List<Constraint> model, BigInteger[] c) {
        // A prepared projection is private and immutable until close.
        // Revalidating all nonzeros can alone exceed a whole visit.
        if (borrowed) return variables == n && rows == model && c == costs;
        if (variables != n || model.size() < m || pending && model.size() != m) return false;
        for (int i = 0; i < n; i++) {
            op();
            if (!costs[i].equals(c[i])) return false;
        }
        if (model == rows) return true;
        for (int i = 0; i < m; i++) {
            op();
            var a = rows.get(i);
            var b = model.get(i);
            if (pending && !a.upper().equals(b.upper())) return false;
            if (a.terms() == b.terms()) continue;
            if (a.terms().size() != b.terms().size()) return false;
            for (var e : a.terms().entrySet()) {
                op();
                if (!e.getValue().equals(b.terms().get(e.getKey()))) return false;
            }
        }
        return true;
    }

    private long layout;
    private void initialize(int variables, List<Constraint> model, BigInteger[] c) {
        n = variables;
        layout = reserveMatrix(model);
        boolean needsPhase = false;
        costs = borrowed ? c : c.clone();
        costScale = 1;
        for (BigInteger v : costs) {
            op();
            needsPhase |= v.signum() > 0;
            costScale = Math.max(costScale, Math.abs(finite(v.doubleValue())));
        }
        installMatrix(model);
        basic = new int[m];
        position = new int[total];
        Arrays.fill(position, -1);
        x = rhs.clone();
        price = new double[total];
        violations = new int[m];
        heapIndex = new int[m];
        for (int r = 0; r < m; r++) {
            op();
            basic[r] = n + r;
            position[n + r] = r;
            mark(r);
        }
        artificial = violationCount > 0 && needsPhase;
        if (!artificial) for (int j = 0; j < n; j++) {
            op();
            price[j] = -finite(c[j].doubleValue() / costScale);
        }
    }

    private int nnz;

    private static long workspace(int columns, int rows, long entries) {
        return 4096L + 192L * ((long) columns + rows) + 32L * entries;
    }

    static boolean canStart(int n, int m, long entries, long grant, long available) {
        // Installation needs two orientations plus a row and column pass.
        return n > 0 && m >= 0 && entries >= 0 && entries < Integer.MAX_VALUE &&
                (long) n + m < Integer.MAX_VALUE && grant > 0 &&
                (2L * (entries + n) + m + OPS - 1) / OPS <= grant &&
                workspace(n, m, entries) <= available;
    }

    static boolean economical(int n, int m, long entries) {
        // A pivot of row degree r and column degree c can couple
        // (r - 1)(c - 1) entries. Estimate the first wave of fill
        // from the two mean degrees. This chooses a representation
        // only. Account for actual factor storage as it grows.
        double row = entries / (double) Math.max(1, m);
        double column = entries / (double) Math.max(1, n);
        long k = Math.min(m, n);
        double width = 1 + Math.max(0, row - 1) * Math.max(0, column - 1);
        double basis = 160L * k + 20 * Math.max(entries, k * Math.min(m, width));
        return workspace(n, m, entries) + basis < CountNumericRelaxation.workspaceBytes(n, m);
    }

    private long reserveMatrix(List<Constraint> model) {
        long count = 0;
        for (var row : model) {
            op();
            count += row.terms().size();
        }
        if (count >= Integer.MAX_VALUE ||
                !canStart(n, model.size(), count, (maximumTicks - ticks) / OPS, budget.availableBytes())) throw new Stop();
        nnz = (int) count;
        long bytes = workspace(n, model.size(), count);
        if (!borrowed) bytes += 256L * ((long) n + model.size() + count);
        reserve(bytes);
        return bytes;
    }

    private void installMatrix(List<Constraint> model) {
        rows = borrowed ? model : List.copyOf(model);
        m = model.size();
        total = m + n;
        latest = latest == null ? new long[m] : Arrays.copyOf(latest, m);
        int old = firstRead == null ? 0 : firstRead.length;
        firstRead = old == 0 ? new int[m] : Arrays.copyOf(firstRead, m);
        Arrays.fill(firstRead, old, m, Integer.MAX_VALUE);
        start = new int[m + 1];
        colStart = new int[n + 1];
        rowIndex = new int[nnz];
        index = new int[nnz];
        value = new double[nnz];
        colValue = new double[nnz];
        rhs = new double[m];
        double[] previousScale = scale;
        scale = new double[m];
        w = new Vector(m);
        d = new Vector(m);
        alpha = new Vector(total);
        int k = 0;
        for (int i = 0; i < m; i++) {
            var row = rows.get(i);
            double a = 1;
            for (var e : row.terms().entrySet()) {
                op();
                int j = e.getKey();
                if (j < 0 || j >= n) throw new Stop();
                index[k] = j;
                colStart[j + 1]++;
                value[k] = finite(e.getValue().doubleValue());
                a = Math.max(a, Math.abs(value[k++]));
            }
            // Keep a small nonzero obligation visible beside large coefficients.
            double bound = Math.abs(finite(row.upper().doubleValue()));
            if (bound != 0 && bound < a * EPS) a = bound;
            // A border and a changed RHS can arrive together. The eta
            // product still represents the old row scaling.
            if (previousScale != null && i < previousScale.length) a = previousScale[i];
            scale[i] = a;
            rhs[i] = finite(row.upper().doubleValue() / a);
            start[i + 1] = k;
        }
        for (int j = 1; j <= n; j++) {
            op();
            colStart[j] += colStart[j - 1];
        }
        var write = colStart.clone();
        for (int i = 0; i < m; i++) for (int q = start[i]; q < start[i + 1]; q++) {
            op();
            int offset = write[index[q]]++;
            rowIndex[offset] = i;
            colValue[offset] = value[q] /= scale[i];
        }
    }

    private void update(List<Constraint> model) {
        int old = m;
        double[] before = rhs;
        if (model.size() > m) {
            long bytes = reserveMatrix(model);
            installMatrix(model);
            basic = Arrays.copyOf(basic, m);
            violations = Arrays.copyOf(violations, m);
            heapIndex = Arrays.copyOf(heapIndex, m);
            position = Arrays.copyOf(position, total);
            price = Arrays.copyOf(price, total);
            x = Arrays.copyOf(x, m);
            // A new basic slack gives [B 0; g_B 1]. Its inverse needs
            // one extra row operation, even when the cut is violated.
            for (int r = old; r < m; r++) {
                op();
                basic[r] = n + r;
                position[n + r] = r;
                d.clear();
                double slack = rhs[r];
                for (int k = start[r]; k < start[r + 1]; k++) {
                    op();
                    int i = position[index[k]];
                    if (i < 0) continue;
                    slack -= value[k] * x[i];
                    d.set(i, value[k]);
                }
                x[r] = finite(slack);
                mark(r);
                addFactor(r, d, true);
            }
            release(layout);
            layout = bytes;
        } else rows = borrowed ? model : List.copyOf(model);
        d.clear();
        for (int i = 0; i < old; i++) {
            op();
            double b = finite(rows.get(i).upper().doubleValue() / scale[i]);
            if (b != before[i]) d.set(i, finite(b - before[i]));
            rhs[i] = b;
        }
        if (d.count != 0) {
            forward(d);
            for (int i = 0; i < d.count; i++) {
                op();
                int r = d.idx[i];
                x[r] = finite(x[r] + d.val[r]);
                mark(r);
            }
        }
    }

    private static final class Vector {
        int count;
        final int[] idx;
        final double[] val;
        final boolean[] used;
        Vector(int size) {
            idx = new int[size];
            val = new double[size];
            used = new boolean[size];
        }
        void set(int i, double v) {
            if (v == 0 && !used[i]) return;
            if (!used[i]) {
                idx[count++] = i;
                used[i] = true;
            }
            val[i] = finite(v);
        }
        void clear() {
            while (count > 0) {
                int i = idx[--count];
                used[i] = false;
                val[i] = 0;
            }
        }
    }

    private static final class Eta {
        final int pivot;
        final double divisor;
        final int[] indices;
        final double[] values;
        final boolean row;
        final long[] prior;
        final long previous;
        double sum;

        Eta(int pivot, double divisor, int[] indices, double[] values, boolean row, long previous) {
            this.pivot = pivot;
            this.divisor = divisor;
            this.indices = indices;
            this.values = values;
            this.row = row;
            this.prior = new long[indices.length];
            this.previous = previous;
        }
    }

    // Each coordinate points at its most recent use. A link holds a
    // one-based factor number and an index (-1 for a pivot).
    private long[] latest;
    // Until a factor actually reads a component that is nonzero in
    // the original column, all earlier updates are identities on it.
    private int[] firstRead;
    private BitSet affected = new BitSet();

    private void addFactor(int r, Vector v, boolean border) {
        int size = 0;
        for (int i = 0; i < v.count; i++) {
            op();
            int t = v.idx[i];
            if (t != r && v.val[t] != 0) size++;
        }
        reserve(160L + 20L * size);
        var id = new int[size];
        var coef = new double[size];
        int k = 0;
        for (int i = 0; i < v.count; i++) {
            op();
            int t = v.idx[i];
            if (t != r && v.val[t] != 0) {
                id[k] = t;
                coef[k++] = v.val[t];
            }
        }
        Eta update = new Eta(r, border ? 1 : v.val[r], id, coef, border, latest[r]);
        int ordinal = factors.size();
        if (!border) firstRead[r] = Math.min(firstRead[r], ordinal);
        factors.add(update);
        long link = ((long) factors.size()) << 32;
        for (int i = 0; i < id.length; i++) {
            op();
            update.prior[i] = latest[id[i]];
            if (border) firstRead[id[i]] = Math.min(firstRead[id[i]], ordinal);
            else latest[id[i]] = link | i;
        }
        latest[r] = link | 0xffffffffL;
    }

    // The inverse basis is a product of elementary column updates
    // and row updates (appended slacks). All are in original row IDs.
    private void forward(Vector v) {
        int begin = factors.size();
        for (int j = 0; j < v.count && begin > 0; j++) {
            op();
            begin = Math.min(begin, firstRead[v.idx[j]]);
        }
        for (int k = begin; k < factors.size(); k++) {
            op();
            var e = factors.get(k);
            apply(v, e, e.row);
        }
    }

    // Reverse substitution on the dependency graph of the updates.
    // Between two pivots of an index its value is constant. Send its
    // contribution only to the elementary operations that read it.
    private void distribute(long link, double value) {
        if (value == 0) return;
        while (link != 0) {
            op();
            int k = (int) (link >>> 32) - 1;
            affected.set(k);
            int i = (int) link;
            if (i < 0) return;
            Eta e = factors.get(k);
            e.sum = finite(e.sum + value * e.values[i]);
            link = e.prior[i];
        }
    }

    private void backward(Vector v) {
        for (int i = 0; i < v.count; i++) {
            op();
            int r = v.idx[i];
            distribute(latest[r], v.val[r]);
        }
        // The backwards walk and BitSet.clear on the highest word
        // each scan at most the active word range over the whole pass.
        scanWords(affected.length());
        for (int k = affected.length() - 1; k >= 0; k = affected.previousSetBit(k - 1)) {
            op();
            affected.clear(k);
            var e = factors.get(k);
            double y = v.val[e.pivot];
            if (!e.row) {
                y = finite((y - e.sum) / e.divisor);
                e.sum = 0;
                v.set(e.pivot, y);
                distribute(e.previous, y);
            } else if (y != 0) {
                // A border subtracts one sparse row from the new slack.
                // Send only the delta to operations before this border.
                for (int i = 0; i < e.indices.length; i++) {
                    op();
                    int r = e.indices[i];
                    double change = finite(-e.values[i] * y);
                    v.set(r, v.val[r] + change);
                    distribute(e.prior[i], change);
                }
            }
        }
    }

    private void apply(Vector v, Eta e, boolean dot) {
        double y = v.val[e.pivot];
        if (dot) {
            for (int i = 0; i < e.indices.length; i++) {
                op();
                y -= e.values[i] * v.val[e.indices[i]];
            }
            v.set(e.pivot, y / e.divisor);
        } else if (y != 0) {
            y /= e.divisor;
            v.set(e.pivot, y);
            for (int i = 0; i < e.indices.length; i++) {
                op();
                int r = e.indices[i];
                v.set(r, v.val[r] - e.values[i] * y);
            }
        }
    }

    private void column(int id) {
        d.clear();
        if (id >= n) d.set(id - n, 1);
        else for (int k = colStart[id]; k < colStart[id + 1]; k++) {
            op();
            d.set(rowIndex[k], colValue[k]);
        }
        forward(d);
    }

    private void productRow(int r) {
        w.clear();
        w.set(r, 1);
        backward(w);
        multiply();
    }

    private void multiply() {
        alpha.clear();
        for (int i = 0; i < w.count; i++) {
            op();
            int r = w.idx[i];
            double y = w.val[r];
            if (y == 0) continue;
            if (position[n + r] < 0) alpha.set(n + r, y);
            for (int k = start[r]; k < start[r + 1]; k++) {
                op();
                int j = index[k];
                if (position[j] < 0) alpha.set(j, alpha.val[j] + y * value[k]);
            }
        }
    }

    private void recomputePrices() {
        w.clear();
        for (int r = 0; r < m; r++) {
            op();
            if (basic[r] < n) w.set(r, costs[basic[r]].doubleValue() / costScale);
        }
        backward(w);
        multiply();
        for (int j = 0; j < total; j++) {
            op();
            if (position[j] < 0)
                price[j] = finite(alpha.val[j] - (j < n ? costs[j].doubleValue() / costScale : 0));
        }
    }

    private int select() {
        int best = -1;
        double ratio = Double.POSITIVE_INFINITY;
        for (int i = 0; i < alpha.count; i++) {
            op();
            int j = alpha.idx[i];
            if (alpha.val[j] >= -EPS) continue;
            double next = finite(Math.max(price[j], 0) / -alpha.val[j]);
            if (next < ratio || next == ratio && (alpha.val[j] < alpha.val[best] || alpha.val[j] == alpha.val[best] && j < best)) {
                best = j;
                ratio = next;
            }
        }
        return best;
    }

    private int improving() {
        int best = -1;
        for (int j = 0; j < total; j++) {
            op();
            if (price[j] < -EPS && (best < 0 || price[j] < price[best])) best = j;
        }
        return best;
    }

    private int ratioTest() {
        int best = -1;
        double ratio = Double.POSITIVE_INFINITY;
        for (int i = 0; i < d.count; i++) {
            op();
            int r = d.idx[i];
            if (d.val[r] <= EPS) continue;
            double next = finite(Math.max(0, x[r]) / d.val[r]);
            if (next < ratio || next == ratio && basic[r] < basic[best]) {
                best = r;
                ratio = next;
            }
        }
        return best;
    }

    private void pivot(int r, int entering, int sign) {
        int leaving = basic[r];
        double a = d.val[r];
        if (a * sign <= EPS || Math.abs(a - alpha.val[entering]) > 1e-7 * Math.abs(a)) throw new Stop();
        double distance = finite(x[r] / a);
        double theta = finite(-price[entering] / a);
        addFactor(r, d, false);
        for (int k = 0; k < d.count; k++) {
            op();
            int i = d.idx[k];
            if (i == r) continue;
            x[i] = finite(x[i] - d.val[i] * distance);
            mark(i);
        }
        for (int k = 0; k < alpha.count; k++) {
            op();
            int j = alpha.idx[k];
            price[j] = finite(price[j] + theta * alpha.val[j]);
        }
        position[leaving] = -1;
        price[leaving] = theta;
        price[entering] = 0;
        basic[r] = entering;
        position[entering] = r;
        x[r] = distance;
        mark(r);
        pivots++;
    }

    private void scanWords(int bits) {
        for (int i = 0; i < ((bits + 63) >>> 6); i++) op();
    }

    private int choose() {
        return violationCount == 0 ? -1 : basic[violations[0]];
    }

    private boolean before(int r, int t) {
        op();
        return x[r] < x[t] || x[r] == x[t] && basic[r] < basic[t];
    }

    private void put(int i, int r) {
        violations[i] = r;
        heapIndex[r] = i + 1;
    }

    private void mark(int r) {
        int slack = basic[r] - n;
        int i = heapIndex[r] - 1;
        if (x[r] < -EPS / (slack < 0 ? 1 : scale[slack])) {
            if (i < 0) i = violationCount++;
        } else {
            if (i < 0) return;
            heapIndex[r] = 0;
            if (i == --violationCount) return;
            r = violations[violationCount];
        }
        while (i > 0) {
            int up = (i - 1) >>> 1;
            if (!before(r, violations[up])) break;
            put(i, violations[up]);
            i = up;
        }
        while (i < violationCount / 2) {
            int child = i * 2 + 1;
            if (child + 1 < violationCount && before(violations[child + 1], violations[child])) child++;
            if (!before(violations[child], r)) break;
            put(i, violations[child]);
            i = child;
        }
        put(i, r);
    }

    private Result optimum() {
        var point = new double[n];
        var dual = new double[m];
        for (int r = 0; r < m; r++) {
            op();
            if (basic[r] < n) point[basic[r]] = Math.max(0, x[r]);
            dual[r] = finite(price[n + r] * costScale / scale[r]);
        }
        for (int r = 0; r < m; r++) {
            op();
            double s = rhs[r];
            double norm = 1 + Math.abs(s);
            for (int k = start[r]; k < start[r + 1]; k++) {
                op();
                double t = value[k] * point[index[k]];
                s -= t;
                norm += Math.abs(t);
            }
            int p = position[n + r];
            if (p >= 0) s -= x[p];
            if (!(Math.abs(s) <= 1e-7 * finite(norm))) throw new Stop();
        }
        pending = false;
        return new Result(point, dual, false, units(), pivots);
    }

    private Result ray() {
        var dual = new double[m];
        for (int i = 0; i < w.count; i++) {
            op();
            int r = w.idx[i];
            dual[r] = finite(Math.max(0, w.val[r]) / scale[r]);
        }
        pending = false;
        return new Result(null, dual, true, units(), pivots);
    }

    private static double finite(double v) {
        if (!Double.isFinite(v)) throw new Stop();
        return v;
    }

    private long units() { return (ticks + OPS - 1) / OPS; }

    private void op() {
        if (ticks >= maximumTicks) throw new Stop();
        if ((++ticks & 255) == 0) flush();
    }
    private void flush() {
        long more = units() - charged;
        charged += more;
        if (more > 0) budget.charge(more);
        else budget.checkpoint();
    }
    private void reserve(long bytes) {
        if (!budget.tryReserve(bytes)) throw new Stop();
        held += bytes;
    }
    private void release(long bytes) {
        held -= bytes;
        budget.release(bytes);
    }

    @Override
    public void close() {
        start = index = colStart = rowIndex = basic = position = null;
        value = colValue = scale = rhs = price = x = null;
        d = w = alpha = null;
        rows = null;
        costs = null;
        violations = heapIndex = null;
        violationCount = 0;
        factors.clear();
        factors.trimToSize();
        latest = null;
        firstRead = null;
        affected = new BitSet();
        if (held > 0) release(held);
        leavingId = -1;
        pending = warm = false;
    }
}
