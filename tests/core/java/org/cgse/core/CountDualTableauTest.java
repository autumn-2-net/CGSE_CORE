// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Random;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;

/** Enumerate the original integral domain, independent of pivots or cuts. */
public final class CountDualTableauTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, 100_000, 8192, 8L << 20, () -> false, System::nanoTime, true);
    }

    private static int cost(int[] x, int[] a, int n) {
        int c = a[n];
        for (int j = 0; j < n; j++) c += x[j] * a[j];
        return Math.max(0, -c);
    }

    private static void oracle(boolean observe, boolean propagate, boolean repeated) {
        oracle(observe, propagate, repeated, false);
    }

    private static void oracle(boolean observe, boolean propagate, boolean repeated, boolean prepaid) {
        var rng = new Random(623104);
        int recovered = 0, priced = 0, skipped = 0, rounded = 0;
        int fixed = 0, open = 0;
        for (int i = 0; i < 2048; i++) {
            int n = 2 + rng.nextInt(3);
            var rows = new int[2 + rng.nextInt(5)][n + 1];
            for (var r : rows) {
                for (int j = 0; j < n; j++) r[j] = rng.nextInt(11) - 5;
                r[n] = rng.nextInt(19) - 12;
            }
            if (repeated) {
                // One extra oracle pass with a common factor on the two
                // purchase rows. The decision domains still include odd counts.
                rows[0][n] *= 2;
                rows[1][n] *= 2;
            }
            int best = Integer.MAX_VALUE;
            var least = new int[]{best, best};
            var x = new int[n];
            scan: for (int state = 0; state < 1 << (2 * n); state++) {
                for (int j = 0; j < n; j++) x[j] = state >> (2 * j) & 3;
                for (int j = 2; j < rows.length; j++) if (cost(x, rows[j], n) != 0) continue scan;
                int a = cost(x, rows[0], n), b = cost(x, rows[1], n);
                least[0] = Math.min(least[0], a);
                least[1] = Math.min(least[1], b);
                best = Math.min(best, a + b);
            }

            var b = budget();
            try (var t = new CountDualTableau(n + 2, b)) {
                if (repeated) t.periodStock(TWO);
                for (int k = 0; k < rows.length; k++) {
                    t.begin(valueOf(rows[k][n]));
                    for (int j = 0; j < n; j++) t.term(j, valueOf(rows[k][j]));
                    // Use an independently enumerated floor and compare
                    // total purchases against the original unshifted model.
                    if (k < 2) {
                        if (prepaid && least[k] > 0 && least[k] < Integer.MAX_VALUE)
                            t.purchase(n + k, valueOf((least[k] + 1) / 2));
                        else t.purchase(n + k);
                    }
                    t.end();
                }
                for (int j = 0; j < n; j++) {
                    t.begin(valueOf(3));
                    t.term(j, ONE.negate());
                    t.end();
                }
                if (observe) t.observePeriod();
                if (propagate) {
                    t.propagateBounds();
                    t.observeExchange();
                }
                int suspensions = 0;
                boolean pending = true;
                while (!t.step() && b.searchWork() < 20_000) {
                    if (!t.atRelaxation()) continue;
                    if (!pending || ++suspensions > (propagate ? 2 : 1) || !observe || t.attained())
                        throw new AssertionError("Invalid suspension " + i);
                    pending = t.periodPending();
                    for (int k = 0; k < 2; k++) {
                        var credit = t.fixedCredit(n + k);
                        if (credit == null) { open++; continue; }
                        if (credit.signum() < 0 || credit.compareTo(valueOf(least[k])) > 0)
                            throw new AssertionError("Bad fractional bound " + i);
                        if (credit.signum() > 0 && least[k] < Integer.MAX_VALUE) fixed++;
                    }
                }
                if (t.attained()) {
                    recovered++;
                    if (t.cuts() > 0) rounded++;
                    for (int j = 0; j < n; j++) {
                        x[j] = t.count(j).intValueExact();
                        if (x[j] > 3 || x[j] < 0) throw new AssertionError("Domain " + i);
                    }
                    for (int j = 2; j < rows.length; j++)
                        if (cost(x, rows[j], n) > 0) throw new AssertionError("Balance " + i);
                    int c = cost(x, rows[0], n), d = cost(x, rows[1], n);
                    if (c + d != best || !t.count(n).equals(valueOf(c)) || !t.count(n + 1).equals(valueOf(d)))
                        throw new AssertionError("Not optimal " + i + " cost=" + (c + d) + " best=" + best);
                    for (int k = 0; k < 2 && t.attained(); k++) {
                        int need = k == 0 ? c : d;
                        if (need == 0) continue;
                        t.checkMinimum(n + k, valueOf(need));
                        while (!t.step() && b.searchWork() < 25_000) {}
                        if (t.attained()) {
                            if (least[k] != need) throw new AssertionError("Invalid independent lower bound " + i);
                            priced++;
                        }
                    }
                } else if (best != Integer.MAX_VALUE) skipped++;
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
        }
        if (recovered < 100 || rounded == 0 || priced == 0) throw new AssertionError("Vacuous sample");
        if (observe && (fixed == 0 || open == 0)) throw new AssertionError("Did not test suspended bounds");
        System.out.println("independent optima=" + recovered + " with cuts=" + rounded +
                " verified lower bounds=" + priced + " feasible without proposal=" + skipped +
                " suspended positive=" + fixed + " undecided=" + open);
    }

    private static void wideAndCancellation() {
        var scale = ONE.shiftLeft(127).add(valueOf(71));
        for (boolean cancel : new boolean[]{false, true}) {
            var b = budget();
            try (var t = new CountDualTableau(2, b)) {
                t.begin(scale.multiply(valueOf(-5)));
                t.term(0, scale.multiply(TWO));
                t.end();
                t.begin(ZERO);
                t.term(0, scale.negate());
                t.purchase(1);
                t.end();
                if (cancel) b.cancel();
                while (!t.step()) {}
                if (cancel || !t.attained() || !t.count(0).equals(valueOf(3)) || !t.count(1).equals(scale.multiply(valueOf(3))))
                    throw new AssertionError("Wide balance");
                t.checkMinimum(1, scale.multiply(valueOf(3)));
                while (!t.step()) {}
                if (!t.attained()) throw new AssertionError("Lost bound");
            } catch (CancellationException e) {
                if (!cancel) throw e;
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Cancellation leak");
        }
    }

    private static void exchangeRounding() {
        // Both rows are streamed after the exact fixed flows are known.
        // The first requires at least four units, the second admits at
        // most four. Only two lots of size 2 can pay exactly four.
        for (int bits : new int[]{3, 30, 31, 61, 62, 63, 96, 150}) {
            var g = ONE.shiftLeft(bits).add(ONE);
            var b = budget();
            try (var t = new CountDualTableau(2, b)) {
                for (int sign : new int[]{-1, 1}) {
                    var u = g.multiply(valueOf(sign));
                    t.begin(ZERO);
                    t.term(0, u.multiply(TWO));
                    t.term(1, u.multiply(valueOf(3)));
                    if (!t.endExchange(g.subtract(ONE).subtract(u.multiply(valueOf(4)))))
                        throw new AssertionError("Declined exchange");
                }
                while (!t.step()) {}
                if (!t.attained() || !t.count(0).equals(TWO) || t.count(1).signum() != 0)
                    throw new AssertionError("Incorrect signed rounding at " + bits);
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Exchange leak");
        }
    }

    // An integral cycle x[i]/w[i] >= x[next]/w[next] forces all ratios
    // equal. x[0] >= 1, w[0] = 1 and minimizing their sum fix the point.
    // Widely spaced ids collide in a small row index. Two rows meeting
    // every pivot exercise intersection, zero removal and relinking.
    private static void sparseCycle(boolean cancel) {
        int[] bits = {0, 31, 30, 62, 1, 32, 60, 2, 63, 61, 96, 127, 7, 3, 15, 31};
        var b = budget();
        try (var t = new CountDualTableau(16 * bits.length, b)) {
            for (int i = 0; i < bits.length; i++) t.minimize(16 * i);
            t.begin(ONE.negate());
            t.term(0, ONE);
            t.end();
            for (int i = 0; i < bits.length; i++) {
                int j = (i + 1) % bits.length;
                t.begin(ZERO);
                t.term(16 * i, ONE.shiftLeft(bits[j]));
                t.term(16 * j, ONE.shiftLeft(bits[i]).negate());
                t.end();
            }
            for (int bit : new int[]{0, 1}) {
                t.begin(ONE.shiftLeft(200));
                for (int i = 0; i < bits.length; i++) {
                    var a = ONE.shiftLeft(127 - bits[i]);
                    t.term(16 * i, (i & 1) == bit ? a : a.negate());
                }
                t.end();
            }
            while (!t.step()) {
                if (cancel && t.pivots() >= 2) b.cancel();
            }
            if (cancel || !t.attained()) throw new AssertionError("Missing sparse solution");
            for (int i = 0; i < bits.length; i++)
                if (!t.count(16 * i).equals(ONE.shiftLeft(bits[i]))) throw new AssertionError("Wrong ratio " + i);
        } catch (CancellationException stopped) {
            if (!cancel) throw stopped;
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Sparse cycle leak");
    }

    private static void checkProducts(BigInteger a, BigInteger b, BigInteger c, BigInteger d) {
        var first = a.multiply(b);
        var second = c.multiply(d);
        if (!CountDualTableau.combine(a, b, c, d).equals(first.add(second)) ||
                CountDualTableau.compareProducts(a, b, c, d) != first.compareTo(second))
            throw new AssertionError("Products " + a + " * " + b + ", " + c + " * " + d);
    }

    // X is needed directly and again by a later forced Y. Both rows
    // initially demand material. Shifting Y can reactivate X at a higher
    // floor (round up the combined demand, not the separate shares).
    private static void delayedFanIn() {
        for (int stock : new int[]{0, 2, 3, 9}) {
            var b = budget();
            try (var t = new CountDualTableau(3, b)) {
                t.begin(ONE.negate());
                t.term(0, valueOf(3));
                t.term(1, valueOf(-7));
                t.end();
                t.begin(ONE.negate());
                t.term(1, ONE);
                t.end();
                t.begin(valueOf(stock));
                t.term(0, ONE.negate());
                t.purchase(2);
                t.end();
                while (!t.step()) {}
                if (!t.attained() || !t.count(0).equals(valueOf(3)) || !t.count(1).equals(ONE)
                        || !t.count(2).equals(valueOf(Math.max(0, 3 - stock))))
                    throw new AssertionError("Incorrect combined floor for " + stock);
                if (stock >= 3 && t.pivots() != 0) throw new AssertionError("Unpropagated demand");
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Shift leak");
        }

        // X >= Y+1 and Y >= X have no fixed point. Neither the local
        // propagation nor the subsequent rejection may run indefinitely.
        var b = budget();
        try (var t = new CountDualTableau(2, b)) {
            t.begin(ONE.negate());
            t.term(0, ONE);
            t.term(1, ONE.negate());
            t.end();
            t.begin(ZERO);
            t.term(0, ONE.negate());
            t.term(1, ONE);
            t.end();
            while (!t.step()) {}
            if (t.attained()) throw new AssertionError("Impossible circulation");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Circulation leak");
    }

    // A multi-source pivot can expose a uniquely forced supplier much
    // later. Every unit of X or Y requires Z, which comes in lots of 3.
    private static void residualSupply(BigInteger units, boolean alternative) {
        var b = budget();
        try (var t = new CountDualTableau(4, b)) {
            t.begin(units.negate());
            t.term(0, ONE);
            t.term(1, ONE);
            t.end();
            t.begin(ZERO);
            t.term(0, ONE.negate());
            if (!alternative) t.term(1, ONE.negate());
            t.term(2, valueOf(3));
            int remaining = t.stockVariable();
            t.end();
            t.begin(ONE);
            t.term(2, TWO.negate());
            t.purchase(3);
            t.end();
            // Make the exempt supplier less sparse. Substitution can
            // introduce a second positive term in the original Z row.
            if (alternative) {
                for (int i = 1; i <= 2; i++) {
                    t.begin(units.add(valueOf(i)));
                    t.term(1, ONE.negate());
                    t.end();
                }
            }
            while (!t.step()) {}
            var lots = alternative ? ZERO : units.add(TWO).divide(valueOf(3));
            var paid = lots.shiftLeft(1).subtract(ONE).max(ZERO);
            if (!t.attained() || !t.count(2).equals(lots) || !t.count(3).equals(paid)
                    || t.count(0).add(t.count(1)).compareTo(units) < 0)
                throw new AssertionError("Substituted deficit for " + units);
            if (!alternative) {
                if (t.cuts() != 0) throw new AssertionError("Fractional pivot on a forced lot");
                if (units.mod(valueOf(3)).signum() == 0) {
                    if (t.count(remaining).signum() != 0) throw new AssertionError("Initial surplus");
                    t.requireTraps(List.of(new CountStockTrap.Cut(List.of(remaining), -1)));
                    while (!t.step()) {}
                    lots = lots.add(ONE);
                    if (!t.attained() || !t.count(2).equals(lots) || !t.count(3).equals(paid.add(TWO))
                            || t.count(remaining).signum() <= 0) throw new AssertionError("Remaining stock");
                }
                t.checkMinimum(2, lots);
                while (!t.step()) {}
                if (!t.attained()) throw new AssertionError("Lost original minimum");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Substitution leak");
    }

    private static void signedProducts() {
        var random = new Random(0x50DA7A);
        var edge = new BigInteger[]{ZERO, ONE, ONE.negate(), valueOf(Long.MIN_VALUE),
                valueOf(Long.MAX_VALUE), ONE.shiftLeft(63), ONE.shiftLeft(63).negate().subtract(ONE),
                ONE.shiftLeft(32).negate(), ONE.shiftLeft(32).subtract(ONE), ONE.shiftLeft(129)};
        for (var a : edge) for (var b : edge) for (var c : edge) for (var d : edge)
            checkProducts(a, b, c, d);
        for (int i = 0; i < 8192; i++) {
            var a = valueOf(random.nextLong());
            var b = valueOf(random.nextLong());
            var c = valueOf(random.nextLong());
            var d = valueOf(random.nextLong());
            checkProducts(a, b, c, d);
            checkProducts(a, b, a.subtract(ONE), b.negate());
            checkProducts(a, b, b.add(ONE), a.negate());
            // The second product differs only in the low limb.
            checkProducts(a, a, a.subtract(ONE), a.add(ONE));
            var wide = i < edge.length ? edge[i] : b.shiftLeft(random.nextInt(97));
            var divisor = wide.abs().add(ONE);
            var multiple = divisor.multiply(c);
            if (!CountDualTableau.content(divisor, multiple).equals(divisor) ||
                    !CountDualTableau.content(divisor, multiple.add(a)).equals(divisor.gcd(a)))
                throw new AssertionError("Content failed on exact or perturbed multiple");
            for (var small : edge) {
                var g = CheckedAmounts.gcd(wide, small);
                if (!g.equals(wide.gcd(small)) || !g.equals(CheckedAmounts.gcd(small, wide)) ||
                        g.signum() > 0 && !CheckedAmounts.quotient(wide, g).multiply(g).equals(wide))
                    throw new AssertionError("GCD " + wide + ", " + small);
            }
        }
    }

    public static void main(String[] args) {
        signedProducts();
        residualSupply(valueOf(9), false);
        residualSupply(TEN, false);
        residualSupply(ONE.shiftLeft(150), false);
        residualSupply(TEN, true);
        delayedFanIn();
        exchangeRounding();
        sparseCycle(false);
        sparseCycle(true);
        wideAndCancellation();
        oracle(false, false, false);
        oracle(true, false, false);
        oracle(true, true, false);
        oracle(true, true, true);
        oracle(true, true, true, true);
        System.out.println("CountDualTableauTest PASS");
    }
}
