// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

public final class CountCreditProofTest {
    private static int checks;

    public static void main(String[] args) {
        projected();
        unbalancedLots();
        stockEquality();
        coupled();
        sources();
        dormantRoutes();
        interrupted();
        System.out.println("CountCreditProofTest passed " + checks + " checks");
    }

    private static BalancedFlow.Material<String> row(List<BalancedFlow.Material<String>> rows, String key,
                                                       long... values) {
        var m = new BalancedFlow.Material<>(key);
        m.index = rows.size();
        for (int i = 0; i < values.length; i++) if (values[i] != 0) m.term(i, valueOf(values[i]));
        rows.add(m);
        return m;
    }

    private static PlanningBudget budget(long memory, AtomicBoolean stopped) {
        return new PlanningBudget(0, 300_000, 300_000, 8192, memory, stopped::get, System::nanoTime, true);
    }

    private static boolean certify(List<BalancedFlow.Material<String>> rows, Map<String, Long> stock,
                                   BigInteger target, BigInteger debt, BigInteger... counts) {
        var b = budget(16L << 20, new AtomicBoolean());
        var original = counts.clone();
        boolean result;
        try (var proof = new CountCreditProof<>(rows, 1, stock, target, debt, counts, b)) {
            while (!proof.done()) {
                b.check();
                proof.advance();
            }
            result = proof.proved();
        }
        check(Arrays.equals(counts, original), "modified candidate");
        check(b.reservedBytes() == 0, "proof leak");
        return result;
    }

    // One R buys two A, one R buys three B, or two R buy both lots.
    // Giving either product the entire value of the joint column
    // fails. With target one the unique prices are 1/2 and 1/3.
    private static List<BalancedFlow.Material<String>> market() {
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        row(rows, "T", 0, 0, 0, 1);
        row(rows, "R", -2, -1, -1).raw = true;
        row(rows, "A", 2, 2, 0, -2);
        row(rows, "B", 3, 0, 3, -3);
        return rows;
    }

    private static boolean tight(List<BalancedFlow.Material<String>> rows, Map<String, Long> stock,
                                 int outstanding, BigInteger... counts) {
        var b = budget(16L << 20, new AtomicBoolean());
        boolean proved = true;
        // Actually check each terminal of the joint bill independently.
        for (int raw = 1; raw <= outstanding; raw++) {
            try (var p = CountCreditProof.withInventory(rows, raw, stock, ONE, ONE, counts, b)) {
                p.tightSupport(new BitSet());
                while (!p.done()) {
                    b.check();
                    p.advance();
                }
                proved &= p.proved();
            }
            check(b.reservedBytes() == 0, "projection leak");
        }
        return proved;
    }

    // A tight supply column alone cannot certify the bill. Both the
    // opening inventory and the unused alternatives must still be tested.
    private static void stockEquality() {
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        row(rows, "T", 0, 1);
        row(rows, "R", -1).raw = true;
        row(rows, "A", 1, -2);
        check(tight(rows, Map.of("A", 1L), 1, ONE, ONE), "one prepaid A");
        check(!tight(rows, Map.of("A", 2L), 1, ONE, ONE), "opening already pays");
        rows.get(0).term(2, ONE);
        rows.get(2).term(2, ONE.negate());
        check(!tight(rows, Map.of("A", 1L), 1, ONE, ONE, ZERO), "dormant cheaper route");
    }

    private static void unbalancedLots() {
        // Each input pays for a different intermediate. Neither price
        // proof can presume the other input is also in short supply.
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        row(rows, "T", 0, 0, 1);
        row(rows, "R", -1).raw = true;
        row(rows, "S", 0, -1).raw = true;
        row(rows, "A", 3, 0, -3);
        row(rows, "B", 0, 7, -7);
        check(tight(rows, Map.of(), 2, ONE, ONE, ONE), "separate prices");
        check(!tight(rows, Map.of("B", 7L), 2, ONE, ONE, ONE), "a prepaid second port");
    }

    private static void projected() {
        // One raw buys one target. Every intermediate has a fractional
        // price, and neither renaming columns nor reversing the order
        // of substitutions changes the certificate.
        for (int n : new int[]{2, 4, 11}) {
            for (boolean reverse : new boolean[]{false, true}) {
                for (boolean upper : new boolean[]{false, true}) {
                    var rows = new ArrayList<BalancedFlow.Material<String>>();
                    row(rows, "T").term(n - 1, ONE);
                    row(rows, "R", -1).raw = true;
                    row(rows, "S", -1).raw = true;
                    for (int j = 1; j < n; j++) {
                        int i = reverse ? n - j : j;
                        var lot = ONE.shiftLeft(i * 16).add(ONE);
                        var h = row(rows, "H" + i);
                        h.term(i - 1, lot);
                        h.term(i, lot.negate());
                    }
                    // K occurs with both signs in the merged constraint,
                    // or is a coproduct that leaves only the lower endpoint.
                    var key = row(rows, "K", upper ? -1 : 1);
                    if (upper) key.term(n - 1, ONE);
                    var counts = new BigInteger[n];
                    Arrays.fill(counts, ONE);
                    var opening = upper ? Map.of("K", 1L) : Map.<String, Long>of();
                    check(tight(rows, opening, 2, counts), "project and lift");
                    check(certify(rows, opening, ONE, ONE, counts), "fixed price projection");
                    for (var m : rows) {
                        var terms = new LinkedHashMap<>(m.terms);
                        m.terms.clear();
                        terms.forEach((i, a) -> m.term(n - 1 - i, a));
                    }
                    check(tight(rows, opening, 2, counts), "renumbered columns");
                    check(certify(rows, opening, ONE, ONE, counts), "renumbered fixed projection");
                    // Initial intermediate stock can replace R entirely.
                    // A chain link with stock must stay in the opening row.
                    var funded = new HashMap<>(opening);
                    funded.put("H1", 65537L);
                    check(!tight(rows, funded, 1, counts), "priced prepaid intermediate");
                    check(!certify(rows, funded, ONE, ONE, counts), "fixed prepaid intermediate");
                    // An unused route may deliver the target without R.
                    rows.get(0).term(n, ONE);
                    rows.get(2).term(n, ONE.negate());
                    var idle = Arrays.copyOf(counts, n + 1);
                    idle[n] = ZERO;
                    check(!tight(rows, opening, 1, idle), "ignored idle column");
                }
            }
        }
    }

    private static void coupled() {
        var m = market();
        check(certify(m, Map.of(), ONE, TWO, ONE, ZERO, ZERO, ONE), "fractional split");
        var large = valueOf(Long.MAX_VALUE);
        check(certify(m, Map.of("R", Long.MAX_VALUE), large, large, large, null, null, large),
                "exact charge beyond long range");
        check(!certify(m, Map.of("T", 1L), ONE, TWO, ONE, ZERO, ZERO, ONE), "ignored target stock");
        check(!certify(m, Map.of("A", 2L), ONE, TWO, ONE, ZERO, ZERO, ONE), "ignored prepaid lot");
        m.get(1).perPush = true;
        check(!certify(m, Map.of(), ONE, TWO, ONE, ZERO, ZERO, ONE), "priced configuration");
        m.get(1).perPush = false;
        row(m, "S", 0, 0, 0, 0, -1).raw = true;
        m.get(2).term(4, TWO);
        check(!certify(m, Map.of(), ONE, TWO, ONE, ZERO, ZERO, ONE, ZERO), "unused cheaper column");
    }

    private static void sources() {
        // A token can also be bought from another terminal. Pricing
        // the chosen binding alone would overcharge the first one.
        var rows = new ArrayList<BalancedFlow.Material<String>>();
        row(rows, "T", 1);
        row(rows, "R", 0, -2, -3).raw = true;
        row(rows, null, -1, 1, 1);
        check(certify(rows, Map.of(), ONE, TWO, ONE, ONE, ZERO), "token fee");
        check(!certify(rows, Map.of(), ONE, valueOf(3), ONE, ZERO, ONE), "cheap binding lost");
        row(rows, "X", 0, 0, 0, -5).raw = true;
        rows.get(2).term(3, ONE);
        check(!certify(rows, Map.of(), ONE, TWO, ONE, ONE, ZERO, ZERO), "alternative payment");

        var rng = new Random(41896500);
        for (int n = 0; n < 512; n++) {
            // A unit target requires a lot of each good. Costs of the
            // three physical ways to obtain it are independent of pricing.
            int a = 1 + rng.nextInt(20), b = 1 + rng.nextInt(20);
            int joint = 1 + rng.nextInt(10), p = 1 + rng.nextInt(6), q = 1 + rng.nextInt(6);
            int cheap = 1 + rng.nextInt(14);
            var r = new ArrayList<BalancedFlow.Material<String>>();
            row(r, "T", 0, 0, 0, 1, 1);
            row(r, "R", -joint, -p, -q, 0, -cheap).raw = true;
            row(r, "A", a, a, 0, -a);
            row(r, "B", b, 0, b, -b);
            check(certify(r, Map.of(), ONE, valueOf(joint), ONE, ZERO, ZERO, ONE, ZERO)
                    == (joint <= Math.min(p + q, cheap)), "joint cost " + n);
        }
    }

    // Both routes make exactly one target. A cheaper alternative must
    // disprove the claimed price even if the point never uses that route.
    private static void dormantRoutes() {
        var rng = new Random(7482901);
        for (int i = 0; i < 256; i++) {
            int direct = 2 + rng.nextInt(19);
            int other = direct + i % 3 - 1;
            int a = 1 + rng.nextInt(10), b = 1 + rng.nextInt(10);
            var rows = new ArrayList<BalancedFlow.Material<String>>();
            row(rows, "T", 1, 0, 0, 1);
            row(rows, "R", -direct, -other).raw = true;
            row(rows, "A", 0, a, -a);
            row(rows, "B", 0, 0, b, -b);
            var claimed = valueOf(direct);
            check(certify(rows, Map.of(), ONE, claimed, ONE, null, ZERO, ZERO) == (direct <= other),
                    "unselected conversion " + i);
            check(!certify(rows, Map.of("A", (long) a), ONE, claimed, ONE, ZERO, ZERO, ZERO),
                    "alternative already in stock " + i);
        }
    }

    private static void interrupted() {
        for (var stop : new int[]{0, 2, 11, 25, 48, 65}) {
            var cancelled = new AtomicBoolean();
            var b = budget(16L << 20, cancelled);
            try (var p = new CountCreditProof<>(market(), 1, Map.of(), ONE, TWO,
                    new BigInteger[]{ONE, ZERO, ZERO, ONE}, b)) {
                for (int j = 0; !p.done(); j++) {
                    if (j == stop) cancelled.set(true);
                    b.check();
                    p.advance();
                }
            } catch (CancellationException expected) {
                check(cancelled.get(), "unexpected cancellation");
            }
            check(b.reservedBytes() == 0, "interrupted proof leak");
        }
    }

    private static void check(boolean ok, String reason) {
        checks++;
        if (!ok) throw new AssertionError(reason);
    }
}
