// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.Random;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;

/** Exact two-source costs, an infeasible equation and a per-turn retry. */
public final class BatchCoverSearchTest {
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 4096, 4096, 4096, 4L << 20, () -> false, System::nanoTime, true);
    }

    private static void pair(BigInteger a, BigInteger c, BigInteger b, BigInteger d, BigInteger amount) {
        // Enumerate the larger batch to the all-single endpoint. No
        // common-factor normalization and no restriction on the period.
        boolean first = a.compareTo(b) >= 0;
        var limit = amount.divide(first ? a : b).intValueExact() + 1;
        var single = ceil(amount, a).multiply(c).min(ceil(amount, b).multiply(d));
        var best = single;
        for (int i = 0; i <= limit; i++) {
            var x = valueOf(i);
            var y = ceil(amount.subtract(x.multiply(first ? a : b)), first ? b : a);
            best = best.min(x.multiply(first ? c : d).add(y.multiply(first ? d : c)));
        }
        var budget = budget();
        try (var search = new BatchCoverSearch(amount, budget, budget.availableBytes())) {
            search.add(a, c);
            search.add(b, d);
            while (true) {
                budget.check();
                if (search.step()) break;
                if (search.complete()) throw new AssertionError("Premature optimum");
            }
            var x = search.count(0);
            var y = search.count(1);
            if (!search.complete() || search.improved() != (best.compareTo(single) < 0) ||
                    x.signum() < 0 || y.signum() < 0 || x.multiply(a).add(y.multiply(b)).compareTo(amount) < 0 ||
                    !x.multiply(c).add(y.multiply(d)).equals(best))
                throw new AssertionError(a + "/" + c + ", " + b + "/" + d + " for " + amount);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Cover leaked");
    }

    private static BigInteger ceil(BigInteger amount, BigInteger unit) {
        return amount.signum() <= 0 ? ZERO : amount.add(unit).subtract(ONE).divide(unit);
    }

    private static void equation(long demand, long... sizes) {
        var budget = budget();
        try (var solve = new CountBalance(sizes.length, budget)) {
            if (!solve.begin(false, valueOf(demand))) throw new AssertionError();
            for (int i = 0; i < sizes.length; i++)
                if (!solve.add(i, valueOf(sizes[i]))) throw new AssertionError();
            solve.end();
            while (!solve.step(1)) {}
            if (solve.point() != null) throw new AssertionError("Overpayment accepted");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Equation leaked");
    }

    private static void scaled() {
        // x=3, 4*x = 5*y + 7*z. Neither supplier fits one 4-unit
        // turn. Both fit the original 12-unit row, exactly once each.
        var budget = budget();
        try (var solve = new CountBalance(3, budget)) {
            if (!solve.begin(false, valueOf(3)) || !solve.add(0, ONE)) throw new AssertionError();
            solve.end();
            if (!solve.begin(false, ZERO) || !solve.add(0, valueOf(-4)) ||
                    !solve.add(1, valueOf(5)) || !solve.add(2, valueOf(7))) throw new AssertionError();
            solve.end();
            while (!solve.step(1)) {}
            var point = solve.point();
            if (point == null || !point[0].equals(valueOf(3)) || !point[1].equals(ONE) || !point[2].equals(ONE))
                throw new AssertionError("Whole row was not retried");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retry leaked");
    }

    private static void cancelled() {
        var budget = budget();
        var a = valueOf(514229);
        var b = valueOf(832040);
        try (var search = new BatchCoverSearch(a.multiply(b).subtract(ONE), budget, budget.availableBytes())) {
            search.add(a, a);
            search.add(b, b);
            if (search.step() || search.complete()) throw new AssertionError("Expected a pending cover");
            budget.cancel();
            try {
                budget.check();
                search.step();
                throw new AssertionError("Ignored cancellation");
            } catch (CancellationException expected) {
                if (search.complete()) throw new AssertionError("Cancelled cover published");
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Cancelled cover leaked");
    }

    public static void main(String[] args) {
        var rng = new Random(3577799);
        for (int i = 0; i < 2048; i++) {
            var scale = i % 4 == 0 ? ONE.shiftLeft(109) : valueOf(1 + rng.nextInt(15));
            var a = valueOf(1 + rng.nextInt(50_000_000)).multiply(scale);
            var b = valueOf(1 + rng.nextInt(50_000_000)).multiply(scale);
            var c = i % 3 == 0 ? a : a.add(valueOf(rng.nextInt(1000)));
            var d = i % 3 == 0 ? b : valueOf(1 + rng.nextInt(60_000_000)).multiply(scale);
            var need = a.multiply(valueOf(1 + rng.nextInt(45))).add(b.multiply(valueOf(1 + rng.nextInt(50))));
            if (i % 2 == 0) need = need.add(ONE);
            pair(a, c, b, d, need);
            pair(b, d, a, c, need);
        }
        // All usable sizes are multiples of three. The last size,
        // despite breaking the GCD, exceeds the whole demand.
        equation(280_627_996L, 103680, 311040, 86400, 667641, 280_627_999L);
        scaled();
        cancelled();
        System.out.println("BatchCoverSearchTest PASS: 4096 mixed covers, exact rows and cancellation");
    }
}
