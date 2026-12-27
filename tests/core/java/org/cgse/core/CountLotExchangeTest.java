// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.CountStockReachability.Deferral.*;
import static org.cgse.core.CountPeriodPipelineTest.recipe;

public final class CountLotExchangeTest {
    private static int checked;

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 300_000, 300_000, 8192, 16L << 20, () -> false, System::nanoTime, true);
    }

    // Three slots: X/Y, Y/Z, X/Y. The first two direct payments
    // exhaust X and Y. The middle slot must be redirected to Z.
    private static void residualFlow(boolean interrupt) {
        var b = new PlanningBudget(0, 8_192, 8_192, 8192, 2L << 20, () -> false, System::nanoTime, true);
        try (var mix = CountLotMix.create(6, 9, 18, b)) {
            check(mix != null, "flow admission");
            mix.preferActive(0);
            for (int i = 0; i < 6; i += 2) {
                for (var sign : List.of(ONE, ONE.negate())) {
                    mix.begin(sign);
                    mix.term(i, sign.negate());
                    mix.term(i + 1, sign.negate());
                    mix.end();
                }
            }
            for (int[] columns : new int[][]{{0,4}, {1,2,5}, {3}}) {
                mix.begin(ONE);
                for (int column : columns) mix.term(column, ONE.negate());
                mix.end();
            }
            boolean done = mix.step();
            if (!interrupt) {
                while (!done) done = mix.step();
                check(mix.solved() && mix.count(3).equals(ONE), "displaced stock");
                check(mix.count(0).add(mix.count(4)).equals(ONE), "duplicate X");
                check(mix.count(1).add(mix.count(5)).equals(ONE), "duplicate Y");
                for (int i = 0; i < 6; i += 2)
                    check(mix.count(i).add(mix.count(i + 1)).equals(ONE), "slot sum");
            }
        }
        check(b.reservedBytes() == 0, "residual graph leak");
    }

    public static void main(String[] args) {
        residualFlow(true);
        residualFlow(false);
        for (int w : new int[]{6, 7, 8, 9, 11, 13, 17}) {
            for (int k = 1; k < w; k++) {
                exchange(k, w, w);
                exchange(k, w, Long.MAX_VALUE / w * w);
            }
        }
        binding();
        sparseOpening();
        splitAlignment();
        strandedDebit();
        density();
        aggregatePools();
        guards();
        physical();
        System.out.println("CountLotExchangeTest passed " + checked + " independent conversion checks");
    }

    private static BalancedFlow.Material<String> add(List<BalancedFlow.Material<String>> rows,
                                                      String key, long... coefficients) {
        var row = new BalancedFlow.Material<>(key);
        row.index = rows.size();
        for (int i = 0; i < coefficients.length; i++) if (coefficients[i] != 0)
            row.term(i, valueOf(coefficients[i]));
        rows.add(row);
        return row;
    }

    // Open one lock, alternate k pairs of 2 and 3, convert w, close
    // the lock. A pooled plan containing only conversions of size w has
    // the same totals but cannot complete even one turn. With counts in
    // multiples of n the D/F stock forces equal numbers of pairs. Then
    // 5*x + w*y = 5*k + w has just one nonnegative integral solution.
    private static void exchange(int k, int w, long n) {
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        long amount = 5L * k + w;
        add(rows, "T", 0, 0, 0, 0, 1);
        add(rows, "P", amount, -2, -3, -w, 0);
        add(rows, "Q", 0, 2, 3, w, -amount);
        add(rows, "Lock", -1, 0, 0, 0, 1);
        add(rows, "A", 1, 0, 0, 0, -1);
        add(rows, "D", 0, -1, 1);
        add(rows, "F", 0, 1, -1);
        add(rows, "R", -1).raw = true;
        add(rows, "B", 0, 0, 0, 0, -1).raw = true;
        var held = Map.of("Lock", 1L, "D", 1L, "R", n - 1, "B", n - 1);
        var b = budget();
        var d = valueOf(n);
        var pooled = d.divide(valueOf(w)).multiply(valueOf(amount));
        BigInteger[] first = {d, ZERO, ZERO, pooled, d};
        try (var reach = new CountStockReachability<>(rows, first.length, held, b)) {
            while (!reach.step()) {}
        }
        var expected = valueOf(k).multiply(d);
        try (var ex = new CountLotExchange<>(rows, List.of(), held, d,
                Map.of("R", ONE, "B", ONE), first, b)) {
            while (!ex.step()) {}
            check(Arrays.equals(ex.result(), new BigInteger[]{d, expected, expected, d, d}),
                    "k=" + k + " w=" + w + " n=" + n + " actual=" + Arrays.toString(ex.result()));
            check(first[3].equals(pooled) && first[1].equals(ZERO), "mutated original point");
        }
        // Pricing without the common pools must also restore the
        // coupling before any proposal can be used for scheduling.
        try (var ex = new CountLotExchange<>(rows, List.of(), held, d,
                Map.of("R", ONE, "B", ONE), first, b, true)) {
            while (!ex.step()) {}
            check(Arrays.equals(ex.result(), new BigInteger[]{d, expected, expected, d, d}),
                    "restored k=" + k + " w=" + w + " n=" + n + " actual=" + Arrays.toString(ex.result()));
        }
        // A pricing point which restores exactly the same counts has not
        // gone through physical validation yet. The same point after an
        // actual scheduling rejection must not be resubmitted endlessly.
        var exact = new BigInteger[]{d, expected, expected, d, d};
        for (boolean restoring : new boolean[]{true, false}) {
            try (var ex = new CountLotExchange<>(rows, List.of(), held, d,
                    Map.of("R", ONE, "B", ONE), exact, b, restoring)) {
                while (!ex.step()) {}
                if (restoring) check(Arrays.equals(ex.result(), exact), "discarded restored pricing point");
                else check(ex.result() == null, "resubmitted rejected point");
            }
        }
        // A single missing credit cannot be borrowed from another row.
        try (var ex = new CountLotExchange<>(rows, List.of(), held, d, Map.of("B", ONE), first, b)) {
            while (!ex.step()) {}
            check(ex.result() == null, "borrowed the missing R");
        }
        try (var ex = new CountLotExchange<>(rows, List.of(), held, d, Map.of("B", ONE), exact, b, true)) {
            while (!ex.step()) {}
            check(ex.result() == null, "accepted unchanged counts without credit");
        }
        check(b.reservedBytes() == 0, "exchange leaked");
        checked++;
    }

    private static void strandedDebit() {
        // The two transfers P->Q form the selected group. Outside it,
        // 1.5 firings of 2Z->2X fit exactly. Rounding down leaves X short
        // and rounding up overdraws Z. The unused 3Z->3X must participate.
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        add(rows, "T", 0, 0, 0, 1);
        add(rows, "P", 3, -1, -2);
        add(rows, "Q", 0, 1, 2, -3);
        add(rows, "X", 0, 0, 0, -1, 2, 3);
        add(rows, "R", -1).raw = true;
        add(rows, "Z", 0, 0, 0, 0, -2, -3).raw = true;
        var held = Map.of("R", 2L, "Z", 3L);
        var b = budget();
        var n = valueOf(3);
        BigInteger[] first = {n, valueOf(9), ZERO, n, ONE, ZERO};
        try (var reach = new CountStockReachability<>(rows, first.length, held, b)) {
            while (!reach.step()) {}
        }
        for (boolean adjust : new boolean[]{false, true}) {
            try (var ex = new CountLotExchange<>(rows, List.of(), held, n, Map.of("R", ONE), first, b)) {
                ex.alignPeriod(true, adjust ? i -> i == 4 : null);
                while (!ex.step()) {}
                var x = ex.result();
                if (!adjust) check(x == null, "frozen deficit accepted");
                else check(x != null && x[0].equals(n) && x[3].equals(n) && x[4].equals(ZERO) && x[5].equals(ONE)
                        && x[1].add(x[2].shiftLeft(1)).equals(valueOf(9)), "stranded X");
                check(first[4].equals(ONE) && first[5].equals(ZERO), "changed suspended counts");
            }
            check(b.reservedBytes() == 0, "reopened exchange leaked memory");
        }
    }

    // One fifth must come through a 1+2 conversion pair. Moving
    // one firing to the other route leaves an impossible withdrawal.
    // Once the two endpoints are aligned, neither conversion count
    // needs to change. This is still a new candidate.
    private static void splitAlignment() {
        for (long repeats : new long[]{31, 2048, 65537, Long.MAX_VALUE / 5}) {
            var rows = new ArrayList<BalancedFlow.Material<String>>();
            add(rows, "T", 0, 0, 0, 1, 1);
            add(rows, "P", 1, -1, -2);
            add(rows, "Q", 0, 1, 2, -3);
            add(rows, "R", -1).raw = true;
            add(rows, "B", 0, 0, 0, -1).raw = true;
            add(rows, "D", 0, 0, 0, 0, -1).raw = true;
            var held = Map.of("R", 3 * repeats - 1, "B", repeats - 1, "D", 4 * repeats);
            var b = budget();
            var d = valueOf(repeats);
            BigInteger[] expected = {valueOf(3 * repeats), d, d, d, valueOf(4 * repeats)};
            try (var reach = new CountStockReachability<>(rows, expected.length, held, b)) {
                while (!reach.step()) {}
            }
            for (var offset : List.of(ONE, ONE.negate())) {
                var source = expected.clone();
                source[3] = source[3].add(offset);
                source[4] = source[4].subtract(offset);
                for (boolean paid : new boolean[]{false, true}) {
                    var before = source.clone();
                    var credits = paid ? Map.of("R", ONE, "B", ONE) : Map.of("R", ONE);
                    for (boolean restoring : new boolean[]{false, true}) {
                        try (var ex = new CountLotExchange<>(rows, List.of(), held, valueOf(5 * repeats),
                                credits, source, b, restoring)) {
                            ex.alignPeriod();
                            while (!ex.step()) {}
                            check(paid ? Arrays.equals(ex.result(), expected) : ex.result() == null,
                                    "split " + repeats + " " + offset + " paid=" + paid + " restore=" + restoring);
                            check(Arrays.equals(source, before), "modified suspended counts");
                        }
                    }
                    check(b.reservedBytes() == 0, "alignment leak");
                    checked++;
                }
            }
        }
    }

    private static void sparseOpening() {
        // 2x + 5y = 4. Requiring one of each route fails. Facts
        // learned from that attempt must not cut off x=2, y=0.
        var b = budget();
        try (var mix = CountLotMix.create(2, 2, 4, b)) {
            mix.preferActive(2);
            for (int sign : new int[]{-1, 1}) {
                mix.begin(valueOf(4 * sign));
                mix.term(0, valueOf(-2 * sign));
                mix.term(1, valueOf(-5 * sign));
                mix.end();
            }
            while (!mix.step()) {}
            check(mix.solved() && mix.count(0).equals(TWO) && mix.count(1).equals(ZERO),
                    "local trial invalidated sparse opening");
        }
        check(b.reservedBytes() == 0, "opening leak");
    }

    private static void density() {
        var b = budget();
        for (int n : new int[]{0, 1}) {
            var rows = new ArrayList<BalancedFlow.Material<String>>();
            add(rows, "T", 0, 0, 0, 0, 1);
            add(rows, "P", 3, -1, -1, -1);
            add(rows, "Q", 0, 1, 1, 1, -3);
            var pool = add(rows, "D", -1, 1, -1, 1, 1);
            pool.fundedRow = n > 0;
            try (var reach = new CountStockReachability<>(rows, 5, Map.of("D", (long) n), b)) {
                check(reach.deferral(ONE, true) == NONE, "used partial index");
                while (!reach.step()) {}
                check(reach.deferral(ONE, false) == (n > 0 ? WORKING : NONE), "wrong exchange domain");
            }
        }
        check(b.reservedBytes() == 0, "density leak");
    }

    private static void aggregatePools() {
        var b = budget();
        for (int pools : new int[]{1, 2}) for (long heldLots : new long[]{13, 49}) {
            var rows = new ArrayList<BalancedFlow.Material<String>>();
            add(rows, "T", 0, 0, 0, 0, 4);
            add(rows, "P", 3, -1, -1, -1);
            add(rows, "Q", 0, 1, 1, 1, -3);
            add(rows, "D", -1, 1, -1, 1).fundedRow = true;
            if (pools == 2) add(rows, "E", 1, -1, -1, 1).fundedRow = true;
            var prepaid = add(rows, "X", 0, 0, 0, 0, 0, 7, -7);
            prepaid.fundedRow = true;
            prepaid.observeLot(7);
            var held = Map.of("D", 2L, "E", 2L, "X", heldLots);
            try (var reach = new CountStockReachability<>(rows, 7, held, b)) {
                while (!reach.step()) {}
                if (heldLots == 49) {
                    check(reach.deferral(valueOf(28), true) == (pools == 2 ? RECURRING_POOLS : NONE), "paid recurring pool");
                    check(reach.deferral(valueOf(28), false) == NONE, "private inventory");
                    continue;
                }
                check(reach.deferral(valueOf(4), false) == NONE, "prepaid branch already covers the order");
                check(reach.deferral(valueOf(5), false) == (pools == 2 ? WORKING : NONE), "aggregate pool pressure");
                check(reach.deferral(valueOf(28), false) == WORKING, "long order with recurring pool");
                check(reach.deferral(valueOf(4), true) == (pools == 2 ? POOLS : NONE), "prepaid pool");
                check(reach.deferral(valueOf(5), true) == (pools == 2 ? WORKING : POOLS), "private credit");
                check(reach.deferral(valueOf(28), true) == WORKING, "long unbacked pool");
                check(prepaid.workingStock(held), "one reusable lot and a partial remainder");
                check(!prepaid.workingStock(Map.of("X", 6L)), "partial working lot");
                check(!prepaid.workingStock(Map.of("X", 14L)), "prepaid multiple lots");
            }
        }
        check(b.reservedBytes() == 0, "aggregate pool leak");
    }

    private static void binding() {
        // The old choice of A has to yield to a mandatory consumer of A.
        // B can pay for all but one selection. Neither consumer may move.
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        add(rows, "T", 1);
        var slot = add(rows, null, -1, 1, 1);
        add(rows, "A", 0, -1, 0, -1);
        add(rows, "B", 0, 0, -1);
        var stock = Map.of("A", 6L, "B", 4L);
        var b = budget();
        BigInteger[] old = {valueOf(5), valueOf(5), ZERO, valueOf(5)};
        try (var reach = new CountStockReachability<>(rows, old.length, stock, b)) {
            while (!reach.step()) {}
        }
        try (var exchange = new CountLotExchange<>(rows, List.of(slot), stock, valueOf(5), Map.of(), old, b)) {
            while (!exchange.step()) {}
            check(Arrays.equals(exchange.result(), new BigInteger[]{valueOf(5), ONE, valueOf(4), valueOf(5)}),
                    "wrong slot total or competitor");
        }
        // Restoring omitted pool columns must allow a partial private
        // payment, then use exactly the one remaining shared A.
        for (boolean enough : List.of(true, false)) {
            var opening = enough ? stock : Map.of("A", 6L, "B", 3L);
            try (var exchange = new CountLotExchange<>(rows, List.of(slot), opening, valueOf(5),
                    Map.of(), old, b, true)) {
                while (!exchange.step()) {}
                var result = exchange.result();
                if (enough) check(Arrays.equals(result, new BigInteger[]{valueOf(5), ONE, valueOf(4), valueOf(5)}),
                        "omitted supply must not erase a shared choice");
                else check(result == null, "exchange invented a private unit");
            }
        }
        check(b.reservedBytes() == 0, "slot leak");
    }

    private static void guards() {
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        add(rows, "T", 1);
        var b = budget();
        var n = b.availableBytes();
        b.reserve(n);
        try (var ex = new CountLotExchange<>(rows, List.of(), Map.of(), ONE, Map.of(), new BigInteger[]{ONE}, b)) {
            check(ex.step() && ex.result() == null, "memory exhaustion");
        }
        b.release(n);
        try (var ex = new CountLotExchange<>(rows, List.of(), Map.of(), ONE, Map.of(), new BigInteger[]{ONE}, b)) {
            b.cancel();
            ex.step();
            throw new AssertionError("missed cancellation");
        } catch (CancellationException expected) {
            check(b.reservedBytes() == 0, "cancellation leak");
        }
    }

    private static void physical() {
        var rules = new ArrayList<>(List.of(
                recipe("open", Map.of("Lock", 1L, "R", 1L), Map.of("A", 1L, "P", 26L)),
                recipe("two", Map.of("D", 1L, "P", 2L), Map.of("F", 1L, "Q", 2L)),
                recipe("three", Map.of("F", 1L, "P", 3L), Map.of("D", 1L, "Q", 3L)),
                recipe("six", Map.of("P", 6L), Map.of("Q", 6L)),
                recipe("close", Map.of("Q", 26L, "A", 1L, "B", 1L), Map.of("Lock", 1L, "T", 1L))));
        var rng = new Random(60279);
        for (int i = 0; i < 18; i++) {
            Collections.shuffle(rules, rng);
            long n = i < 9 ? 3 : 3_000_000_003L;
            var held = Map.of("Lock", 1L, "D", 1L, "R", n - (i % 3 > 0 ? 1 : 0), "B", n - (i % 3 == 2 ? 1 : 0));
            var b = budget();
            try (var trial = new BalanceTrial<>(new GraphCompiler<>(rules), "T", n, held, Set.of(),
                    false, i % 3 > 0, b, System.nanoTime())) {
                while (!trial.step()) {}
                var plan = trial.result();
                check(plan != null, "no witness " + i + " " + b.diagnostics());
                var expected = i % 3 == 0 ? Map.of() : i % 3 == 1 ? Map.of("R", ONE) : Map.of("R", ONE, "B", ONE);
                check(plan.missingExact().equals(expected), "unexpected bill " + plan.missingExact());
                var opening = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", n, plan.seeds());
                check(opening.equals(plan.initialExact()), "unpaid prefix");
                opening.forEach((key, need) -> check(need.compareTo(valueOf(held.getOrDefault(key, 0L))
                        .add(plan.missingExact().getOrDefault(key, ZERO))) <= 0, "hidden credit " + key));
                var funded = new GraphPlan<>("T", n, false, plan.steps(), plan.recipes(), opening, plan.seeds(),
                        Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
                PlanVerifier.verify(funded);
                PlanVerifier.verifyRuntimeInventory(funded);
                checked++;
            }
            check(b.reservedBytes() == 0, "physical leak");
        }
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
