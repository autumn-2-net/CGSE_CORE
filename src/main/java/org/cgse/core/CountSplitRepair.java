// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * A cheaper bill on the face of a known execution. A stock row drawn
 * equally by two operations can be parameterized as (x, capacity - x).
 * Reassign those operations, including unused siblings. Fix every other
 * count. Only the existing exact balance and physical replay may accept it.
 */
final class CountSplitRepair<K> implements AutoCloseable {
    private final List<BalancedFlow.Material<K>> rows;
    private final BigInteger[] count, slack;
    private final PlanningBudget budget;
    private final int[] column;
    private final ArrayList<Group> groups = new ArrayList<>();
    private final ArrayList<Band> bands = new ArrayList<>();
    private long memory;
    private enum Stage { PAIRS, PRICE, BANDS, ROUND, MOVE, EXCHANGE, LIFT, DONE }
    private Stage stage = Stage.PAIRS;
    private int cursor, paid, best = -1, inc, dec, source;
    private int[] order;
    private double[] scratch;
    private int[] touched;
    private double score, lowest;
    private boolean solved, canDropA = true, canDropB = true;

    private static final class Group {
        final int a, b;
        final boolean shortfall;
        long total;
        double x, weight;

        Group(int a, int b, long total, boolean shortfall) {
            this.a = a;
            this.b = b;
            this.total = total;
            this.shortfall = shortfall;
        }
    }

    private static final class Band {
        final double[] change;
        final double scale, debitA, debitB;
        double balance;
        Band(double[] change, double balance, double norm, double debitA, double debitB) {
            this.change = change;
            this.balance = balance;
            scale = 1 / norm;
            this.debitA = debitA;
            this.debitB = debitB;
        }
    }

    static <K> CountSplitRepair<K> open(List<BalancedFlow.Material<K>> rows, BigInteger[] count,
                                         BigInteger[] slack, PlanningBudget budget) {
        // Include room to restore the expanded reverse firing order.
        long bytes = 1536L + 160L * count.length;
        if (!budget.tryReserveSpare(bytes)) return null;
        return new CountSplitRepair<>(rows, count, slack, budget, bytes);
    }

    private CountSplitRepair(List<BalancedFlow.Material<K>> rows, BigInteger[] count,
                             BigInteger[] slack, PlanningBudget budget, long bytes) {
        this.rows = rows;
        this.count = count;
        this.slack = slack;
        this.budget = budget;
        memory = bytes;
        column = new int[count.length];
    }

    boolean step() {
        budget.check();
        switch (stage) {
            case PAIRS -> pair();
            case PRICE -> price();
            case BANDS -> band();
            case ROUND -> round();
            case MOVE -> single();
            case EXCHANGE -> exchange();
            case LIFT -> lift();
            case DONE -> {}
        }
        return stage == Stage.DONE;
    }

    private void pair() {
        if (cursor == rows.size()) {
            cursor = 0;
            stage = paid < 2 ? Stage.DONE : Stage.PRICE;
            return;
        }
        int i = cursor++;
        var row = rows.get(i);
        if (row.terms.size() < 2 || row.key == null || row.perPush) return;
        // A returned lot can leave a zero term. Count nonzero debits, not
        // stored entries. Reachability and returns remain replay obligations.
        int a = -1, b = -1;
        BigInteger cost = null;
        for (var entry : row.terms.entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            var value = entry.getValue();
            if (value.signum() == 0) continue;
            int j = entry.getKey();
            if (column[j] != 0 || value.signum() > 0 || b >= 0) return;
            if (a < 0) {
                cost = value;
                a = j;
            } else if (value.equals(cost)) b = j;
            else return;
        }
        if (b < 0) return;
        var uses = count[a].add(count[b]);
        boolean owes = slack[i].signum() < 0;
        if (owes) {
            if (!row.raw) return;
            uses = uses.subtract(CheckedAmounts.ceilDiv(slack[i].negate(), cost.negate()));
        }
        if (uses.signum() < 0 || uses.bitLength() > 52 || !owes && uses.signum() == 0) return;
        groups.add(new Group(a, b, uses.longValue(), owes));
        column[a] = groups.size();
        column[b] = -groups.size();
        if (owes) paid++;
    }

    // One additional lot of a previously paid input can open several
    // intervals at once. Prefer a large product of output lot sizes.
    private void price() {
        if (cursor < rows.size()) {
            var row = rows.get(cursor++);
            budget.wordOperations(1, row.terms.size());
            for (var e : row.terms.entrySet()) {
                int id = column[e.getKey()];
                if (id != 0 && e.getValue().signum() > 0) {
                    var group = groups.get(Math.abs(id) - 1);
                    if (group.shortfall) {
                        group.weight += Math.log1p(e.getValue().doubleValue());
                        budget.wordOperations(8, 1);
                    }
                }
            }
            return;
        }
        int n = groups.size();
        budget.wordOperations(4 * n, n);
        order = new int[n];
        scratch = new double[n];
        touched = new int[n];
        var random = new SplittableRandom(n);
        for (int j = 0; j < n; j++) {
            var g = groups.get(j);
            if (g.shortfall && (best < 0 || g.weight > groups.get(best).weight)) best = j;
            int k = random.nextInt(j + 1);
            order[j] = order[k];
            order[k] = j;
        }
        groups.get(best).total++;
        for (var g : groups) g.x = .5 * g.total;
        cursor = 0;
        stage = Stage.BANDS;
    }

    // For row r, a unit transferred from b to a changes its balance by
    // A[r,a] - A[r,b]. Center first. Opposing rows become a two-sided
    // interval without discovering the pairs or generating a product.
    private void band() {
        if (cursor == rows.size()) {
            cursor = 0;
            // With only fixed or redundant balances the integral split is free.
            stage = Stage.ROUND;
            return;
        }
        int i = cursor++;
        var row = rows.get(i);
        // An unrelated raw deficit may be left unchanged. Never allow
        // an increase. Ignore fixed co-products without scanning all pairs.
        double balance = row.raw ? Math.max(0, slack[i].doubleValue()) : slack[i].doubleValue();
        int used = 0, terms = row.terms.size();
        double debitA = 0, debitB = 0;
        budget.wordOperations(4 * terms, terms);
        for (var e : row.terms.entrySet()) {
            int j = e.getKey(), id = column[j];
            if (id == 0 || e.getValue().signum() == 0) continue;
            int c = Math.abs(id) - 1;
            double a = e.getValue().doubleValue();
            if (c == best) {
                if (id > 0) debitA = a;
                else debitB = a;
            }
            // At most two nonzero terms can touch each pair.
            if (scratch[c] == 0) touched[used++] = c;
            scratch[c] += id > 0 ? a : -a;
            balance += (groups.get(c).x - count[j].doubleValue()) * a;
        }
        budget.wordOperations(3 * used, 2 * used);
        double norm = 0, radius = 0;
        for (int j = 0; j < used; j++) {
            int c = touched[j];
            double a = scratch[c];
            norm += a * a;
            radius += Math.abs(a) * groups.get(c).x;
        }
        if (!Double.isFinite(norm) || !Double.isFinite(balance) || norm == 0 && balance < 0) {
            stage = Stage.DONE;
        } else if (balance < radius) {
            long bytes = 128L + 8L * groups.size();
            if (!budget.tryReserveSpare(bytes)) { stage = Stage.DONE; return; }
            memory += bytes;
            budget.wordOperations(0, groups.size());
            bands.add(new Band(scratch.clone(), balance, norm, debitA, debitB));
        } else {
            // Bound the slack after the worst split of a skipped row.
            canDropA &= balance - radius >= debitA;
            canDropB &= balance - radius >= debitB;
        }
        for (int j = 0; j < used; j++) scratch[touched[j]] = 0;
    }

    // Nearest bounded integer in the current one-dimensional least squares
    // problem. Every assignment includes the discrepancy of earlier ones.
    private void round() {
        int i = order[cursor++];
        var g = groups.get(i);
        double d = 0, norm = 0;
        budget.wordOperations(8 * bands.size() + 3, 2 * bands.size());
        for (var r : bands) {
            double a = r.change[i] * r.scale;
            d += a * r.balance;
            norm += a * r.change[i];
        }
        long x = Math.max(0L, Math.min(g.total, Math.round(g.x - (norm > 0 ? d / norm : 0))));
        for (var r : bands) r.balance += (x - g.x) * r.change[i];
        g.x = x;
        if (cursor == order.length) begin();
    }

    private void begin() {
        cursor = 0;
        inc = dec = -1;
        lowest = score = loss(-1, -1, Double.POSITIVE_INFINITY);
        if (score != 0) { stage = Stage.MOVE; return; }
        // The opened lot may itself have become redundant. A free
        // proposal still goes through the same exact physical replay.
        var g = groups.get(best);
        budget.wordOperations(2 * bands.size(), bands.size());
        for (var r : bands) {
            canDropA &= r.balance >= r.debitA;
            canDropB &= r.balance >= r.debitB;
        }
        if (canDropA && g.x > 0) { g.x--; g.total--; }
        else if (canDropB && g.x < g.total) g.total--;
        stage = Stage.LIFT;
    }

    private double loss(int up, int down, double limit) {
        double value = 0;
        int visits = 0;
        for (var r : bands) {
            visits++;
            double a = r.balance;
            if (up >= 0) a += r.change[up];
            if (down >= 0) a -= r.change[down];
            if (a < 0) value += a * a * r.scale;
            if (value >= limit) break;
        }
        budget.wordOperations(5 * visits + 1, visits * 2);
        return value;
    }

    private void tryMove(int up, int down) {
        double v = loss(up, down, lowest);
        if (v < lowest && (v == 0 || lowest - v > Math.ulp(score))) {
            lowest = v;
            inc = up;
            dec = down;
        }
    }

    private void single() {
        int i = order[cursor++];
        var g = groups.get(i);
        if (g.x < g.total) tryMove(i, -1);
        if (g.x > 0) tryMove(-1, i);
        if (cursor == order.length) {
            if (lowest < score) apply();
            else { cursor = source = 0; stage = Stage.EXCHANGE; }
        }
    }

    private void exchange() {
        int i = order[source];
        var g = groups.get(i);
        if (g.x < g.total) {
            int j = order[cursor++];
            if (j != i && groups.get(j).x > 0) tryMove(i, j);
            if (cursor < order.length) return;
        }
        if (lowest < score) apply();
        else if (++source == order.length) stage = Stage.DONE;
        else cursor = 0;
    }

    private void apply() {
        budget.wordOperations(2 * bands.size(), 2 * bands.size());
        if (inc >= 0) groups.get(inc).x++;
        if (dec >= 0) groups.get(dec).x--;
        for (var r : bands) {
            if (inc >= 0) r.balance += r.change[inc];
            if (dec >= 0) r.balance -= r.change[dec];
        }
        begin();
    }

    private void lift() {
        var g = groups.get(cursor++);
        long x = (long) g.x;
        count[g.a] = BigInteger.valueOf(x);
        count[g.b] = BigInteger.valueOf(g.total - x);
        if (cursor == groups.size()) {
            solved = true;
            stage = Stage.DONE;
        }
    }

    boolean solved() { return solved; }
    @Override public void close() { budget.release(memory); memory = 0; }
}
