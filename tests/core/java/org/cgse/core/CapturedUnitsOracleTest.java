// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CapturedBounds.Order;
import org.cgse.core.CapturedBounds.Price;
import org.cgse.core.CapturedBounds.Rule;
import org.cgse.core.CapturedRecipe.Amount;
import org.cgse.core.CapturedRecipe.Candidate;
import org.cgse.core.CapturedRecipe.Input;
import org.cgse.core.CapturedRecipe.InputMode;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.InputMode.*;

/**
 * Physical counterexamples for the raw-unit and support relaxations. Only tiny
 * test rules are expanded. The oracle has no domain cursor, flow model or plan summary.
 */
public final class CapturedUnitsOracleTest {
    private static final int T = 0, A = 1, B = 2, C = 3, D = 4, N = 5;
    private static final long SEED = 0x11_16_f00dL;
    private static int actions, words, bills, nontrivial, separators, lowerBounds, lpPrices;

    public static void main(String[] args) {
        directed();
        activation();
        var random = new Random(SEED);
        for (int sample = 0; sample < 96; sample++) {
            var rules = new ArrayList<Rule<Integer>>();
            rules.add(randomRule(random, T));
            if (sample % 3 != 0) rules.add(randomRule(random, random.nextInt(N)));
            var external = new LinkedHashSet<Integer>();
            var stock = new LinkedHashMap<Integer, Long>();
            var mandatory = new LinkedHashMap<Integer, Long>();
            for (int k = 0; k < N; k++) {
                if (random.nextInt(9) == 0) external.add(k);
                if (random.nextBoolean()) stock.put(k, 1L + random.nextInt(8));
                if (random.nextInt(7) == 0) mandatory.put(k, 1L + random.nextInt(5));
            }
            var q = new Order<>(T, 1 + random.nextInt(4), stock, external, mandatory, sample % 5 != 0);
            try {
                inspect(rules, q, random);
                Collections.reverse(rules);
                inspect(rules, q, random);
            } catch (AssertionError failure) {
                throw new AssertionError("seed=" + SEED + " sample=" + sample + " order=" + q + " rules=" + rules,
                        failure);
            }
        }
        check(nontrivial > 0 && separators > 0 && lowerBounds > 0 && lpPrices > 0, "vacuous price coverage");
        System.out.println("CapturedUnitsOracleTest seed=" + SEED + " actions=" + actions + " words=" + words +
                " bills=" + bills + " nontrivial=" + nontrivial + " separators=" + separators +
                " supports=" + lowerBounds + " LP=" + lpPrices);
    }

    private static Rule<Integer> randomRule(Random random, int output) {
        var rows = new ArrayList<Input<Integer>>();
        int slots = 1 + random.nextInt(2);
        for (int i = 0; i < slots; i++) {
            var choices = new ArrayList<Candidate<Integer>>();
            int count = 1 + random.nextInt(2);
            for (int j = 0; j < count; j++) {
                int key = random.nextInt(N), kind = random.nextInt(8);
                Integer after = random.nextInt(4) == 0 ? random.nextInt(N) : null;
                choices.add(new Candidate<>(new Amount<>(key, 1 + random.nextInt(5)), after, kind < 2, kind == 1));
            }
            rows.add(new Input<>(1 + random.nextInt(2), choices, InputMode.values()[random.nextInt(3)]));
        }
        var outputs = new ArrayList<Amount<Integer>>();
        outputs.add(new Amount<>(output, 1 + random.nextInt(3)));
        if (random.nextBoolean()) outputs.add(new Amount<>(random.nextInt(N), random.nextInt(3)));
        return new Rule<>(rows, outputs, random.nextBoolean());
    }

    /** Physical debits and same-push credits including locked read arcs. */
    private static final class Push {
        Rule<Integer> recipe;
        final int[] take = new int[N], give = new int[N], produced = new int[N];
        int gross;
        int net(int k) { return give[k] - take[k]; }
        void produce(int k, int n) { give[k] += n; produced[k] += n; if (k == T) gross += n; }
    }

    private static boolean split(Input<Integer> slot, boolean external) {
        return slot.mode() == MIXED || slot.mode() == LEGACY && !external && slot.multiplier() < 10;
    }

    // Count in base "number of alternatives" for each individual copy.
    // The same binding may occur in several copy orders. This is intentional.
    private static List<Push> expand(List<Rule<Integer>> rules) {
        var result = new ArrayList<Push>();
        for (var r : rules) {
            int tuples = 1;
            for (var slot : r.inputs()) {
                long digits = split(slot, r.external()) ? slot.multiplier() : 1;
                check(digits <= 4, "oracle copy limit");
                for (int i = 0; i < digits; i++) tuples = Math.multiplyExact(tuples, slot.candidates().size());
            }
            check(tuples <= 64, "oracle binding limit");
            for (int tuple = 0; tuple < tuples; tuple++) for (int batch = 1; batch <= 2; batch++) {
                int value = tuple;
                var p = new Push();
                p.recipe = r;
                for (var slot : r.inputs()) {
                    int radix = slot.candidates().size();
                    int pick = value % radix;
                    value /= radix;
                    for (int copy = 0; copy < slot.multiplier(); copy++) {
                        if (copy != 0 && split(slot, r.external())) { pick = value % radix; value /= radix; }
                        var item = slot.candidates().get(pick);
                        int k = item.stack().what(), unit = Math.toIntExact(item.stack().amount());
                        p.take[k] += unit * (item.configuration() ? 1 : batch);
                        if (item.reusable()) p.give[k] += unit;
                        if (item.remaining() != null) p.produce(item.remaining(), batch);
                    }
                }
                for (var output : r.outputs()) p.produce(output.what(), Math.toIntExact(output.amount()) * batch);
                result.add(p);
            }
        }
        actions += result.size();
        return result;
    }

    // Find the least initial payment for a concrete word by literally running
    // each debit, covering any shortage before issuing the corresponding credit.
    private static int activationChecks;
    private static void execute(Order<Integer> q, CapturedActivation<Integer> cuts, Push first, Push second,
                                Set<Map<Integer, BigInteger>> found) {
        words++;
        int[] onHand = new int[N], borrowed = new int[N];
        for (int k = 0; k < N; k++) onHand[k] = Math.toIntExact(q.stock().getOrDefault(k, 0L));
        int gain = 0;
        for (var p : new Push[]{first, second}) {
            if (p == null) continue;
            gain += p.net(T);
            for (int k = 0; k < N; k++) {
                int shortage = Math.max(0, p.take[k] - onHand[k]);
                borrowed[k] += shortage;
                onHand[k] += shortage - p.take[k];
            }
            for (int k = 0; k < N; k++) onHand[k] += p.give[k];
        }
        // Net manufacture is sufficient. A plan requiring a stronger turnover proof is not used.
        if (q.force() && gain < q.amount()) return;
        var bill = new LinkedHashMap<Integer, BigInteger>();
        for (int k = 0; k < N; k++) {
            if (q.external().contains(k)) continue;
            long goal = q.required().getOrDefault(k, 0L) + (k == T ? q.amount() : 0);
            long n = borrowed[k] + Math.max(0L, goal - onHand[k]);
            if (n > 0 && k == T) return;
            if (n > 0) bill.put(k, valueOf(n));
        }
        // Pay each accepted word's own actual debits. An alleged need
        // must fit its purchases plus all ungated outputs. Unchanged
        // configurations never count as new supply.
        for (var e : cuts.deficits().entrySet()) {
            int k = e.getKey();
            var got = bill.getOrDefault(k, ZERO);
            if (first != null && cuts.credits(first.recipe, k)) got = got.add(valueOf(first.produced[k]));
            if (second != null && cuts.credits(second.recipe, k)) got = got.add(valueOf(second.produced[k]));
            check(got.compareTo(e.getValue()) >= 0, "startup cut refuted by funded word " + bill);
            activationChecks++;
        }
        found.add(Map.copyOf(bill));
    }

    private static CapturedBounds<Integer> kernel(List<Rule<Integer>> rules, Order<Integer> q) {
        return new CapturedBounds<>(rules, q, () -> {}, x -> {});
    }

    private static void inspect(List<Rule<Integer>> rules, Order<Integer> q, Random random) {
        var all = expand(rules);
        var found = new LinkedHashSet<Map<Integer, BigInteger>>();
        var cuts = kernel(rules, q).activation();
        execute(q, cuts, null, null, found);
        for (var p : all) {
            execute(q, cuts, p, null, found);
            for (var other : all) execute(q, cuts, p, other, found);
        }
        bills += found.size();
        var kernel = kernel(rules, q);
        var units = kernel.new Units();
        var offers = new LinkedHashSet<Price<Integer>>();
        offers.add(units.direct(Map.of()));
        int min = units.distinctRawDeficits();
        for (var bill : found) {
            check(min <= bill.size(), "support lower bound exceeds an executable purchase " + bill);
            if (min > 0) lowerBounds++;
            if (!bill.isEmpty() && offers.size() < 6) offers.add(units.direct(bill));
        }
        // Physical aggregation can strengthen the GCD, never weaken it. Compare
        // all residues across shortages and surpluses without using any raw-key index.
        for (int k = 0; k < N; k++) {
            BigInteger gcd = ZERO;
            boolean returned = false;
            for (var p : all) {
                gcd = gcd.gcd(valueOf(p.take[k]));
                returned |= p.give[k] > 0;
            }
            for (int extra = 0; extra <= 16; extra++) {
                var residue = units.unusable(k, valueOf(extra));
                if (returned || q.external().contains(k) || k == T) check(residue.signum() == 0, "non-raw rounding");
                if (gcd.signum() > 0) {
                    long room = extra + q.stock().getOrDefault(k, 0L) - q.required().getOrDefault(k, 0L);
                    check(residue.signum() >= 0 && residue.compareTo(valueOf(room).mod(gcd)) <= 0,
                            "discarded more than the physical residue");
                }
            }
        }
        for (int i = 0; i < 12; i++) {
            var weights = new LinkedHashMap<Integer, BigInteger>();
            for (int k = 0; k < N; k++) {
                int n = random.nextInt(6);
                if (n > 0 && !q.external().contains(k)) weights.put(k, valueOf(n));
            }
            int gross = q.force() && !q.external().contains(T) ? random.nextInt(5) : 0;
            offers.add(new Price<>(weights, valueOf(gross)));
        }
        for (var price : offers) {
            if (!price.present() || !rules.stream().allMatch(r -> kernel.admits(price, r))) continue;
            checkPrice(rules, q, all, found, price);
        }
    }

    private static void checkPrice(List<Rule<Integer>> rules, Order<Integer> q, List<Push> all,
                                   Set<Map<Integer, BigInteger>> found, Price<Integer> price) {
        for (var p : all) {
            var value = price.gross().multiply(valueOf(p.gross));
            for (int k = 0; k < N; k++)
                value = value.add(price.keys().getOrDefault(k, ZERO).multiply(valueOf(p.net(k))));
            check(value.signum() <= 0, "admitted cut creates value on a physical push " + price);
        }
        var b = kernel(rules, q);
        var u = b.new Units();
        var gap = u.gap(price);
        if (gap.signum() > 0) separators++;
        for (var bill : found) {
            var excess = u.excess(price, gap, bill);
            check(excess.signum() >= 0, "executable word refutes price " + price + " bill=" + bill);
            if (gap.signum() > 0) for (int k = 1; k < N; k++) if (b.forces(price, k))
                check(bill.containsKey(k), "price forces absent payment " + k);
            if (bill.isEmpty()) continue;
            nontrivial++;
            // Rebuild the entire order with fresh stock, once before and once after
            // a unit decrement. The two gaps must agree with both marginal formulas.
            var fundedGap = reprice(rules, q, price, bill, -1);
            check(fundedGap.equals(excess.negate()), "bill excess was computed against stale stock");
            for (int k : bill.keySet()) {
                var delta = u.marginal(price, k, bill);
                check(delta.equals(reprice(rules, q, price, bill, k).subtract(fundedGap)), "wrong step at a lot edge");
                if (delta.compareTo(excess) <= 0) continue;
                for (var other : found) {
                    if (other.getOrDefault(k, ZERO).compareTo(bill.get(k)) >= 0) continue;
                    boolean smaller = true;
                    for (var e : other.entrySet())
                        if (e.getValue().compareTo(bill.getOrDefault(e.getKey(), ZERO)) > 0) smaller = false;
                    check(!smaller, "marginal cut excludes an executable improvement");
                }
            }
        }
    }

    private static BigInteger reprice(List<Rule<Integer>> rules, Order<Integer> q, Price<Integer> price,
                                      Map<Integer, BigInteger> bill, int lower) {
        var inventory = new LinkedHashMap<>(q.stock());
        bill.forEach((k, n) -> inventory.merge(k, n.longValueExact(), Long::sum));
        if (lower >= 0) inventory.compute(lower, (k, n) -> n == 1L ? null : n - 1L);
        var funded = new Order<>(T, q.amount(), inventory, q.external(), q.required(), q.force());
        var revised = kernel(rules, funded);
        return revised.new Units().gap(price);
    }

    private static void lp(List<Rule<Integer>> rules, Order<Integer> q, Map<Integer, BigInteger> bill, boolean expect) {
        var budget = new PlanningBudget(60_000, 1_000_000, 32L << 20, () -> false, () -> 0L);
        var b = kernel(rules, q);
        try (var model = new CapturedPriceSearch<>(rules, q, bill, true, budget, b.activation(), b.new Units())) {
            int steps = 0;
            while (!model.step()) check(++steps < 32768, "unbounded pricing continuation");
            Price<Integer> price = model.price();
            check(price.present() == expect, "unexpected continuous separation " + price + " " + rules);
            if (expect) {
                lpPrices++;
                for (var r : rules) check(b.admits(price, r), "LP ignored a binding or return");
                check(b.deficit(price).signum() > 0, "nonpositive LP separation");
                var all = expand(rules);
                var paid = new LinkedHashSet<Map<Integer, BigInteger>>();
                var cuts = b.activation();
                for (var p : all) {
                    execute(q, cuts, p, null, paid);
                    for (var other : all) execute(q, cuts, p, other, paid);
                }
                check(paid.contains(bill), "the designated bill has no physical witness");
                checkPrice(rules, q, all, paid, price);
            }
        }
        check(budget.reservedBytes() == 0, "pricing retained workspace");
    }

    private static Candidate<Integer> item(int key, long n) {
        return new Candidate<>(new Amount<>(key, n), null, false);
    }

    private static Input<Integer> row(int n, InputMode mode, List<Candidate<Integer>> values) {
        return new Input<>(n, values, mode);
    }

    private static Rule<Integer> target(List<Input<Integer>> rows, int amount) {
        return new Rule<>(rows, List.of(new Amount<>(T, amount)), false);
    }

    private static void activation() {
        var choices = List.of(item(C, 1), item(D, 1));
        var random = new Random(SEED + 1);
        for (var mode : List.of(MIXED, INDIVISIBLE)) {
            var take = row(2, mode, List.of(item(A, 1), item(A, 3)));
            var split = row(2, mode, choices);
            var growth = new Rule<>(List.of(take), List.of(new Amount<>(A, 3)), false);
            var delivery = target(List.of(take, split), 3);
            var alternate = target(List.of(row(1, mode, List.of(item(A, 1)))), 4);
            var returned = new Rule<>(List.of(row(1, mode, List.of(
                    new Candidate<>(new Amount<>(D, 1), A, false), item(C, 1)))),
                    List.of(new Amount<>(B, 1)), true);
            var free = target(List.of(split), 1);
            var logical = new Rule<>(List.of(row(1, mode, List.of(
                    new Candidate<>(new Amount<>(A, 1), null, true, true)))), List.of(new Amount<>(T, 2)), true);
            for (int n = 1; n <= 6; n++) for (int a = 0; a <= 2; a++) for (boolean force : List.of(false, true)) {
                var q = new Order<>(T, n, Map.of(A, (long)a, T, 1L, B, 3L, D, 1L), Set.of(), Map.of(), force);
                for (var add : List.of(alternate, returned, free, logical)) {
                    var rules = List.of(growth, delivery, add);
                    inspect(rules, q, random);
                    if (add == free || add == logical)
                        check(kernel(rules, q).activation().deficits().isEmpty(), "free target bypass ignored");
                }
            }
        }
        check(activationChecks > 0, "no executable startup words");
        System.out.println("Activation checks=" + activationChecks);
    }

    private static void directed() {
        var random = new Random(SEED ^ 0x1234);
        var first = row(1, INDIVISIBLE, List.of(item(A, 4), item(B, 4)));
        var second = row(1, MIXED, List.of(item(C, 6), item(D, 6)));
        var disjoint = List.of(target(List.of(first, second), 3));
        var q = new Order<>(T, 5, Map.of(A, 7L, B, 3L, C, 11L, D, 5L), Set.of(), Map.of(), true);
        check(kernel(disjoint, q).new Units().distinctRawDeficits() == 2, "two independent lots");
        inspect(disjoint, q, random);
        var shared = row(1, INDIVISIBLE, List.of(item(A, 4), item(B, 4), item(C, 6)));
        var overlap = List.of(target(List.of(shared, second), 3));
        check(kernel(overlap, q).new Units().distinctRawDeficits() <= 1, "C can pay both groups");
        inspect(overlap, q, random);
        var lower = new Order<>(T, 3, q.stock(), Set.of(), Map.of(), true);
        check(kernel(disjoint, lower).new Units().distinctRawDeficits() == 0, "single run is stocked");

        var raw = List.of(target(List.of(row(1, INDIVISIBLE, List.of(item(A, 4)))), 1));
        var reserve = new Order<>(T, 1, Map.of(A, 1L), Set.of(), Map.of(A, 3L), true);
        var units = kernel(raw, reserve).new Units();
        var price = new Price<>(Map.of(A, ONE), valueOf(4));
        check(units.unusable(A, ZERO).equals(TWO), "negative balance rounded toward zero");
        check(units.gap(price).equals(valueOf(8)), "mandatory reserve residue lost");
        check(units.excess(price, valueOf(8), Map.of(A, valueOf(6))).signum() == 0, "exact reserve funding");
        inspect(raw, reserve, random);
        lp(raw, reserve, Map.of(A, valueOf(6)), true);
        var cheaper = new Rule<Integer>(List.of(), List.of(new Amount<>(T, 1)), false);
        var noReserve = new Order<>(T, 1, Map.of(), Set.of(), Map.of(), true);
        lp(List.of(raw.get(0), cheaper), noReserve, Map.of(A, valueOf(4)), false);
        var alternatives = List.of(target(List.of(row(2, MIXED, List.of(item(A, 2), item(B, 3)))), 1));
        lp(alternatives, noReserve, Map.of(A, valueOf(4)), true);
        var returns = new Rule<>(List.of(row(1, MIXED, List.of(new Candidate<>(new Amount<>(B, 1), T, false)))),
                List.of(new Amount<>(C, 1)), false);
        var emittedB = new Order<>(T, 1, Map.of(), Set.of(B), Map.of(), true);
        lp(List.of(raw.get(0), returns), emittedB, Map.of(A, valueOf(4)), false);

        var choices = List.of(item(A, 3), item(B, 3));
        var available = new Order<>(T, 1, Map.of(A, 29L), Set.of(), Map.of(), true);
        for (var mode : InputMode.values()) {
            var rule = target(List.of(row(10, mode, choices)), 1);
            var u = kernel(List.of(rule), available).new Units();
            check(u.unusable(A, ZERO).longValueExact() == (mode == MIXED ? 2 : 29), "slot-width granularity");
        }
        var logical = new Candidate<>(new Amount<>(A, 4), null, true, true);
        var config = new Candidate<>(new Amount<>(A, 4), null, true, false);
        var returned = new Candidate<>(new Amount<>(D, 1), A, false);
        for (var c : List.of(logical, config, returned)) {
            var hidden = new Rule<>(List.of(new Input<>(1, List.of(c))), List.of(new Amount<>(C, 1)), false);
            for (var all : List.of(List.of(raw.get(0), hidden), List.of(hidden, raw.get(0)))) {
                check(kernel(all, available).new Units().unusable(A, ZERO).signum() == 0, "non-raw debit rounded");
                inspect(all, available, random);
            }
        }
        // Exact inventory is one short of (2^63 - 1)^2. Do not expand this domain.
        var max = valueOf(Long.MAX_VALUE);
        var wide = new Order<>(T, Long.MAX_VALUE, PlanningInventory.exactSnapshot(
                Map.of(A, max.pow(2).subtract(ONE))), Set.of(), Map.of(), true);
        var amount = target(List.of(row(1, INDIVISIBLE, List.of(item(A, Long.MAX_VALUE)))), 1);
        var w = kernel(List.of(amount), wide).new Units();
        var high = new Price<>(Map.of(A, ONE), max);
        check(w.gap(high).equals(max) && w.distinctRawDeficits() == 1, "wide lot shortage");
        check(w.excess(high, max, Map.of(A, ONE)).signum() == 0 &&
                w.marginal(high, A, Map.of(A, ONE)).equals(max), "wide payment threshold");
    }

    private static void check(boolean pass, String reason) {
        if (!pass) throw new AssertionError(reason);
    }
}
