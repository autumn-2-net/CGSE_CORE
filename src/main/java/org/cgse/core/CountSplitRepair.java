// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * A cheaper bill on the face of a known execution. A stock row drawn
 * equally by two operations can be parameterized as (x, capacity - x).
 * Reassign those operations, including unused siblings. Fix every other
 * count. A terminal scout can also propose full lots of a shared raw
 * input. Unused capacity may safely result in extra output on a trial.
 * Original balance checks and physical replay remain mandatory.
 */
final class CountSplitRepair<K> implements AutoCloseable {
    private final List<BalancedFlow.Material<K>> rows;
    private final BigInteger[] count, slack;
    private RecipeCountModel<K> root, terminal;
    private Set<K> payable;
    // Index of an input whose common output would exceed this stock
    // split. This controls the proposal, never a solver conclusion.
    private int forced = -1;
    private boolean trimmed, stockOnly, deferred;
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
        boolean needed;
        long total;
        long leftLimit = Long.MAX_VALUE, rightLimit = Long.MAX_VALUE;

        long high() { return Math.min(total, leftLimit); }
        long low() { return Math.max(0, total - rightLimit); }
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

    // Try the terminal projection on actual stock before dropping every
    // purchased-material row. At most one raw input may need an import.
    static <K> CountSplitRepair<K> propose(RecipeCountModel<K> root, RecipeCountModel<K> terminal,
                                            Set<K> payable, BigInteger[] lower, PlanningBudget budget) {
        int relaxations = root.rowKeys.size() - terminal.rowKeys.size();
        if (relaxations < 2 || relaxations > lower.length / 2) return null;
        var p = CountSplitRepair.<K>open(List.of(), lower, null, budget);
        if (p != null) { p.root = root; p.terminal = terminal; p.payable = payable; }
        return p;
    }

    private void source(int i) {
        var key = root.rowKeys.get(i);
        var row = root.constraints.get(i);
        if (row.terms().size() != 2 || row.upper().signum() < 0) return;
        int first = -1;
        long batch = 0;
        for (var entry : row.terms().entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int j = entry.getKey();
            if (column[j] != 0 || count[j].signum() != 0 || entry.getValue().signum() <= 0) return;
            var slots = root.recipes.get(j).slots();
            if (slots.size() != 1 || slots.get(0).reusable() || slots.get(0).configuration() ||
                    !key.equals(slots.get(0).key()) ||
                    entry.getValue().bitLength() > 63 || entry.getValue().longValue() != slots.get(0).amount()) return;
            if (first < 0) {
                first = j;
                batch = slots.get(0).amount();
            } else {
                if (slots.get(0).amount() != batch) return;
                var capacity = row.upper();
                if (batch != 1) {
                    // An extra firing of a batch may debit more than one
                    // unit. Try this face with existing whole lots only.
                    budget.operation(PlanningBudget.Operation.INTEGER, capacity.bitLength());
                    capacity = capacity.divide(entry.getValue());
                    stockOnly = true;
                }
                if (capacity.bitLength() > 52) return;
                groups.add(new Group(first, j, capacity.longValueExact(), true));
                column[first] = groups.size();
                column[j] = -groups.size();
                paid++;
            }
        }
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

    void afterTrim() { trimmed = true; }

    private void pair() {
        if (cursor == (root == null ? rows.size() : root.rowKeys.size())) {
            cursor = 0;
            if (root != null && paid != root.rowKeys.size() - terminal.rowKeys.size()) {
                stage = Stage.DONE;
                return;
            }
            stage = paid == 0 || trimmed && paid <= 1 ? Stage.DONE : Stage.PRICE;
            return;
        }
        int i = cursor++;
        if (root != null) {
            if (payable.contains(root.rowKeys.get(i))) {
                int n = groups.size();
                source(i);
                if (n == groups.size()) stage = Stage.DONE;
            }
            return;
        }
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
        int lots = 0;
        if (owes) {
            if (!row.raw) return;
            var billed = CheckedAmounts.ceilDiv(slack[i].negate(), cost.negate());
            uses = uses.subtract(billed);
            // Opening one lot is an improvement even on a single raw
            // material if the verified order needed multiple lots.
            lots = billed.equals(BigInteger.ONE) ? 1 : 2;
        }
        if (uses.signum() < 0 || uses.bitLength() > 52 || !owes && uses.signum() == 0) return;
        groups.add(new Group(a, b, uses.longValue(), owes));
        column[a] = groups.size();
        column[b] = -groups.size();
        paid += lots;
    }

    // Only spend the full raw stock if some required output can only come
    // from this pair at a common rate. Otherwise a small order could drain
    // a large inventory. The lower point need not be complete; this filter
    // is never used for pruning or for a negative conclusion.
    private void demand(ExactLinearProgram.Constraint row) {
        int first = 0;
        BigInteger rate = null, rest = row.upper();
        boolean paired = false;
        for (var e : row.terms().entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int j = e.getKey();
            BigInteger v = e.getValue();
            if (v.signum() > 0) {
                if (count[j].signum() > 0) {
                    budget.operation(PlanningBudget.Operation.INTEGER,
                            Math.max(rest.bitLength(), count[j].bitLength() + v.bitLength()));
                    rest = rest.subtract(v.multiply(count[j]));
                }
            } else if (v.signum() < 0) {
                int id = column[j];
                if (id == 0 || paired) return;
                if (first == 0) { first = id; rate = v; }
                else if (id == -first && v.equals(rate)) paired = true;
                else return;
            }
        }
        if (paired) {
            var g = groups.get(Math.abs(first) - 1);
            budget.operation(PlanningBudget.Operation.INTEGER, Math.max(rest.bitLength(), rate.bitLength() + 52));
            var full = rate.multiply(BigInteger.valueOf(g.total));
            if (rest.compareTo(full.subtract(rate)) < 0) g.needed = true;
            if (rest.compareTo(full) < 0) {
                int group = Math.abs(first) - 1;
                if (forced >= 0 && forced != group) stage = Stage.DONE;
                forced = group;
            }
        }
    }

    // One additional lot of a previously paid input can open several
    // intervals at once. Prefer a large product of output lot sizes.
    private void price() {
        if (paid > 1 && !stockOnly && cursor < (root == null ? rows.size() : terminal.constraints.size())) {
            int i = cursor++;
            if (root != null) demand(terminal.constraints.get(i));
            var items = root == null ? rows.get(i).terms : terminal.constraints.get(i).terms();
            budget.wordOperations(1, items.size());
            for (var e : items.entrySet()) {
                int id = column[e.getKey()];
                int sign = e.getValue().signum();
                if (id != 0 && (root == null ? sign > 0 : sign < 0)) {
                    var group = groups.get(Math.abs(id) - 1);
                    if (group.shortfall) {
                        group.weight += Math.log1p(Math.abs(e.getValue().doubleValue()));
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
            // Missing evidence of saturation is not a reason to skip a
            // stock trial. It does not justify buying stock either.
            if (root != null && !g.needed) stockOnly = true;
            if (g.shortfall && (best < 0 || g.weight > groups.get(best).weight)) best = j;
            int k = random.nextInt(j + 1);
            order[j] = order[k];
            order[k] = j;
        }
        // On a verified one-lot bill, try discharging that last lot.
        // The existing paid point remains owned by CountSupplySearch.
        if (forced >= 0) best = forced;
        if (stockOnly && forced >= 0) { stage = Stage.DONE; return; }
        if (paid > 1 && !stockOnly) groups.get(best).total++;
        for (var g : groups) {
            g.x = .5 * g.total;
            if (stockOnly) g.leftLimit = g.rightLimit = 0;
        }
        cursor = 0;
        stage = Stage.BANDS;
    }

    // No one supplier needs more firings than it would take that
    // supplier alone to cover its largest remaining delivery. This is
    // only a preference for the saturated proposal, never a root bound.
    private void useful(ExactLinearProgram.Constraint row) {
        var need = row.upper().negate();
        for (var e : row.terms().entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int j = e.getKey();
            if (column[j] != 0) {
                if (e.getValue().signum() > 0) { stage = Stage.DONE; return; }
            } else if (count[j].signum() > 0) {
                budget.operation(PlanningBudget.Operation.INTEGER,
                        Math.max(need.bitLength(), count[j].bitLength() + e.getValue().bitLength()));
                need = need.add(e.getValue().multiply(count[j]));
            }
        }
        if (need.signum() <= 0) return;
        for (var e : row.terms().entrySet()) {
            budget.operation(PlanningBudget.Operation.SCAN, 0);
            int id = column[e.getKey()];
            if (id == 0 || e.getValue().signum() >= 0) continue;
            var g = groups.get(Math.abs(id) - 1);
            long previous = id > 0 ? g.leftLimit : g.rightLimit;
            if (previous >= g.total) continue;
            budget.operation(PlanningBudget.Operation.INTEGER, Math.max(need.bitLength(), e.getValue().bitLength()));
            var value = CheckedAmounts.ceilDiv(need, e.getValue().negate());
            long cap = value.bitLength() > 52 ? g.total : Math.min(g.total, value.longValue());
            if (id > 0) g.leftLimit = Math.max(previous, cap);
            else g.rightLimit = Math.max(previous, cap);
        }
    }

    // For row r, a unit transferred from b to a changes its balance by
    // A[r,a] - A[r,b]. Center first. Opposing rows become a two-sided
    // interval without discovering the pairs or generating a product.
    private void band() {
        if (cursor == (root == null ? rows.size() : terminal.constraints.size())) {
            cursor = 0;
            // Only exact material replay accepts a free proposal. A positive
            // aggregate reserve at raw capacity suggests slack, even when the
            // split had to open one artificial lot to test its coverage.
            if (root != null && !stockOnly && forced < 0 && paid > 1 && canDropA && canDropB) {
                budget.wordOperations(4 * bands.size(), bands.size());
                double margin = 0;
                for (var r : bands) margin += r.balance - .5 * (r.debitA + r.debitB);
                if (margin > 0) {
                    var g = groups.get(best);
                    g.total--;
                    g.x -= .5;
                    budget.wordOperations(3 * bands.size(), bands.size());
                    for (var r : bands) r.balance -= .5 * (r.debitA + r.debitB);
                    stockOnly = deferred = true;
                }
            }
            stage = Stage.ROUND;
            return;
        }
        int i = cursor++;
        if (stockOnly) {
            useful(terminal.constraints.get(i));
            if (stage == Stage.DONE) return;
        }
        var items = root == null ? rows.get(i).terms : terminal.constraints.get(i).terms();
        // The count model uses positive debits, the balance model negative ones.
        double balance = root != null ? terminal.constraints.get(i).upper().doubleValue() :
                rows.get(i).raw ? Math.max(0, slack[i].doubleValue()) : slack[i].doubleValue();
        int used = 0, terms = items.size();
        double debitA = 0, debitB = 0;
        budget.wordOperations(4 * terms, terms);
        for (var e : items.entrySet()) {
            int j = e.getKey(), id = column[j];
            double a = e.getValue().doubleValue();
            if (root != null) {
                a = -a;
                if (id == 0) balance += count[j].doubleValue() * a;
            }
            if (id == 0 || a == 0) continue;
            int c = Math.abs(id) - 1;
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
        // If even two independent upper estimates cannot absorb the
        // stock, a saturated split would necessarily waste input.
        if (g.low() > g.high()) { stage = Stage.DONE; return; }
        double d = 0, norm = 0;
        budget.wordOperations(8 * bands.size() + 3, 2 * bands.size());
        for (var r : bands) {
            double a = r.change[i] * r.scale;
            d += a * r.balance;
            norm += a * r.change[i];
        }
        // A post-trim proposal shares its service window with physical
        // replay. Prefer one active supplier per pair to keep the word short.
        long x = trimmed ? (d > 0 ? 0 : g.total) :
                Math.max(g.low(), Math.min(g.high(), Math.round(g.x - (norm > 0 ? d / norm : 0))));
        for (var r : bands) r.balance += (x - g.x) * r.change[i];
        g.x = x;
        if (cursor == order.length) begin();
    }

    private void begin() {
        cursor = 0;
        inc = dec = -1;
        lowest = score = loss(-1, -1, Double.POSITIVE_INFINITY);
        if (score != 0) {
            if (trimmed) stage = cover() ? Stage.LIFT : Stage.DONE;
            else stage = Stage.MOVE;
            return;
        }
        if (paid == 1 || stockOnly) { stage = Stage.LIFT; return; }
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
        if (g.x < g.high()) tryMove(i, -1);
        if (g.x > g.low()) tryMove(-1, i);
        if (cursor == order.length) {
            if (lowest < score) apply();
            else if (root != null && !deferred && cover()) stage = Stage.LIFT;
            else { cursor = source = 0; stage = Stage.EXCHANGE; }
        }
    }

    // Cover the residual through the already charged input (strictly
    // below its trimmed cost) or the proposed terminal import.
    // If the two consumers supply disjoint products, the largest
    // uncovered lot count on each side suffices for this fixed split.
    // Otherwise prefer the higher output. Keep this a proposal only.
    private boolean cover() {
        if (root != null && !deferred && forced != best) return false;
        var g = groups.get(best);
        // The deferred trial may restore just the single priced unit.
        long ceiling = deferred ? g.total + 2 : 1L << 52;
        if (trimmed) {
            budget.operation(PlanningBudget.Operation.INTEGER,
                    Math.max(count[g.a].bitLength(), count[g.b].bitLength()));
            var old = count[g.a].add(count[g.b]);
            if (old.bitLength() > 52) return false;
            ceiling = old.longValue();
        }
        if (g.total + 1 >= ceiling) return false;
        budget.wordOperations(6 * bands.size(), 3 * bands.size());
        double a = 0, b = 0;
        for (var r : bands) {
            if (r.debitA < 0 || r.debitB < 0) return false;
            if (r.balance >= 0) continue;
            if (r.debitA > 0 && r.debitA >= r.debitB)
                a = Math.max(a, Math.ceil(-r.balance / r.debitA));
            else if (r.debitB > 0)
                b = Math.max(b, Math.ceil(-r.balance / r.debitB));
            else return false;
        }
        if (!(a + b > 0 && a + b < ceiling - g.total)) return false;
        g.x += a;
        g.total += (long) (a + b);
        cursor = 0;
        return true;
    }

    private void exchange() {
        int i = order[source];
        var g = groups.get(i);
        if (g.x < g.high()) {
            int j = order[cursor++];
            if (j != i && groups.get(j).x > groups.get(j).low()) tryMove(i, j);
            if (cursor < order.length) return;
        }
        if (lowest < score) apply();
        else if (++source == order.length) stage = deferred && cover() ? Stage.LIFT : Stage.DONE;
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
