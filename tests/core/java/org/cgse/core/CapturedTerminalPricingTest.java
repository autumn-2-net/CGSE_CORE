// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

/** Exact physical debits for priced substitutions, shared producers and preview priorities. */
public final class CapturedTerminalPricingTest {
    private static PlanningBudget budget(int work) {
        return new PlanningBudget(0, work, work, 8192, 4L << 20, () -> false, System::nanoTime);
    }

    private static Input<String> fixed(String key) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, 1), null, false)));
    }

    private static CapturedCatalog.Entry<String> entry(String key, List<Input<String>> inputs) {
        return new CapturedCatalog.Entry<>(key, key,
                new CapturedRecipe<>(inputs, List.of(new Amount<>(key, 1)), false, false));
    }

    // T consumes both A and B, B also consumes A. Discovery and execution
    // orders differ. At A the per-key unit is k+2. Once divided by it the
    // debit is independent of the supplier. Removing one raw item loses
    // one whole normalized unit and buying one raw item restores at most one.
    private static void order(GraphMode mode, boolean reverse, int missing, boolean interrupt) {
        long n = 360_000_000L;
        var stock = new LinkedHashMap<String, Long>();
        var rows = new ArrayList<Input<String>>();
        for (int i = 0; i < 6; i++) {
            var options = new ArrayList<Candidate<String>>();
            long copies = 1 + i % 3;
            for (int k = 0; k < 8; k++) {
                String key = "k" + k;
                long price = (k + 2L) * (i + 2L);
                options.add(new Candidate<>(new Amount<>(key, price), null, false));
                // The hidden witness assigns a permutation of 1..8 parts
                // of 2*n firings. It spends every unit before withholding.
                long fires = 2 * n / 36 * (1 + (k + i) % 8);
                stock.merge(key, fires * price * copies, Math::addExact);
            }
            if (reverse) Collections.reverse(options);
            rows.add(new Input<>(copies, options, i % 2 == 0 ? InputMode.INDIVISIBLE : InputMode.MIXED));
        }
        var expected = new HashMap<String, BigInteger>();
        for (int i = 0; i < missing; i++) {
            String key = "k" + (i * 4 + 1);
            stock.merge(key, -1L, Math::addExact);
            expected.put(key, ONE);
        }
        if (reverse) Collections.reverse(rows);
        var entries = new ArrayList<>(List.of(entry("T", List.of(fixed("A"), fixed("B"))),
                entry("A", rows), entry("B", List.of(fixed("A")))));
        if (reverse) Collections.reverse(entries);
        var b = budget(250_000);
        var catalog = new CapturedCatalog<>(entries);
        try (var work = catalog.begin("T", n, stock, false, true, b).graphMode(mode).conditionalPreviews(true)) {
            boolean paid = false, stopped = false;
            long revision = 0;
            while (!work.step()) {
                var live = work.latest();
                if (live.revision() == revision || live.plan() == null) continue;
                revision = live.revision();
                var word = live.plan();
                // A different source can pay the whole order with a single
                // material. A lower type count alone cannot replace the two
                // unit deficits already checked in the original inventory.
                if (missing == 2 && word.missingExact().equals(expected)) paid = true;
                else if (paid) throw new AssertionError("replaced paid bill " + word.missingExact());
                if (!interrupt || !paid || word.alternatives().isEmpty()) continue;
                long search = b.searchWork(), compile = b.compilationWork();
                var cut = work.limited(new PlanningBudget.Exhausted(PlanningStatus.Stop.MEMORY_LIMIT)).plan();
                if (cut != work.latest().plan() || !PlanRetention.sameWitness(word, cut) ||
                        cut.alternatives().isEmpty() || search != b.searchWork() || compile != b.compilationWork())
                    throw new AssertionError("changed bill or charged after interruption");
                for (var sibling : cut.alternatives()) PlanVerifier.verify(sibling.fundedForVerification());
                stopped = true;
                break;
            }
            if (interrupt && !stopped) throw new AssertionError("missing cross-source handoff");
            var plan = work.result().plan();
            if (plan.status().executable() != (missing == 0) || !expected.equals(plan.missingExact()))
                throw new AssertionError(mode + " " + reverse + " " + missing + " " + plan.missingExact() + " " + b.diagnostics());
            var funded = plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var debit = new HashMap<String, BigInteger>();
            var count = ZERO;
            for (var e : plan.patternTimesExact().entrySet()) {
                var r = plan.recipes().get(e.getKey());
                if (!r.outputs().containsKey("A")) continue;
                count = count.add(e.getValue());
                for (var s : r.slots()) debit.merge(s.key(), valueOf(s.amount()).multiply(e.getValue()), BigInteger::add);
            }
            if (!count.equals(valueOf(2 * n)) || !debit.keySet().equals(stock.keySet())) throw new AssertionError(debit);
            stock.forEach((k, v) -> {
                if (!valueOf(v).add(expected.getOrDefault(k, ZERO)).equals(debit.get(k))) throw new AssertionError(k);
            });
        }
        if (b.reservedBytes() != 0) throw new AssertionError("binding leak");
    }

    // A legal partition uses (2,0,2), (2,0,2), (0,3,1), (2,0,1) in row order.
    // Pricing a tentative refill before trying the actual stock used to lose
    // this witness to a local work limit.
    private static void stockFirst() {
        int[][] keys = {{1, 2, 0}, {3, 0, 1}, {0, 3, 1}, {1, 3, 0}};
        int[][] prices = {{40, 80, 64}, {1, 48, 18}, {80, 10, 50}, {15, 12, 24}};
        var b = budget(16_000).unitCompatibility((a, z) -> true);
        var balance = new LinkedHashMap<Integer, BigInteger>();
        int[] initial = {160, 198, 80, 34};
        for (int i = 0; i < initial.length; i++) balance.put(i, valueOf(initial[i]));
        var selected = new ArrayList<Map<Integer, BigInteger>>();
        try (var matcher = new CapturedStackMatching<>(balance, b)) {
            for (int i = 0; i < keys.length; i++) {
                var costs = new LinkedHashMap<Integer, BigInteger>();
                for (int j = 0; j < 3; j++) costs.put(keys[i][j], valueOf(prices[i][j]));
                selected.add(new LinkedHashMap<>());
                if (!matcher.add(costs.keySet(), ONE, valueOf(i == 3 ? 3 : 4), selected.get(i), costs))
                    throw new AssertionError("admission");
            }
            while (!matcher.step()) {}
            if (matcher.declined() != null) throw new AssertionError(matcher.declined());
            for (int i = 0; i < keys.length; i++) {
                int need = i == 3 ? 3 : 4;
                for (int j = 0; j < 3; j++) {
                    int key = keys[i][j];
                    int used = selected.get(i).getOrDefault(key, ZERO).intValueExact();
                    initial[key] -= used * prices[i][j];
                    need -= used;
                    if (used < 0) throw new AssertionError(selected);
                }
                if (need != 0) throw new AssertionError(selected);
            }
            for (int k = 0; k < initial.length; k++) {
                if (initial[k] < 0 || !balance.get(k).equals(valueOf(initial[k]))) throw new AssertionError(selected);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("allocation leak");
    }

    // A chain of slots with many parallel stocks. The original payment
    // saturates every key. Prices in each slot equal its weight times the
    // key multiplier, so losing one item on two keys costs at least two.
    private static void parallelStocks(boolean reverse) {
        int[] weights = {7, 11, 19, 31};
        int width = 128;
        var prices = new ArrayList<Map<Integer, BigInteger>>();
        var used = new ArrayList<Map<Integer, BigInteger>>();
        var need = new long[weights.length];
        var initial = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < weights.length; i++) {
            prices.add(new LinkedHashMap<>());
            used.add(new LinkedHashMap<>());
        }
        for (int j = 0; j < width * (weights.length - 1); j++) {
            int k = reverse ? width * (weights.length - 1) - 1 - j : j;
            int a = k / width;
            for (int i = a; i <= a + 1; i++) {
                long count = 100_000_003L + (i + 1L) * (k + 7);
                var price = valueOf(weights[i] * (3L + k % 11));
                need[i] += count;
                prices.get(i).put(k, price);
                initial.merge(k, price.multiply(valueOf(count)), BigInteger::add);
            }
        }
        initial.merge(17, ONE.negate(), BigInteger::add);
        initial.merge(280, ONE.negate(), BigInteger::add);
        var balance = new LinkedHashMap<>(initial);
        var b = budget(50_000);
        try (var match = new CapturedStackMatching<>(balance, b)) {
            for (int j = 0; j < weights.length; j++) {
                int i = reverse ? weights.length - 1 - j : j;
                var pay = prices.get(i);
                if (!match.add(pay.keySet(), ONE, valueOf(need[i]), used.get(i), pay)) throw new AssertionError();
            }
            while (!match.step()) {}
            if (match.declined() != null) throw new AssertionError(match.declined());
        }
        for (int i = 0; i < weights.length; i++) {
            for (var e : used.get(i).entrySet()) {
                if (e.getValue().signum() < 0) throw new AssertionError(e);
                need[i] -= e.getValue().longValueExact();
                var cost = prices.get(i).get(e.getKey()).multiply(e.getValue());
                initial.merge(e.getKey(), cost.negate(), BigInteger::add);
            }
            if (need[i] != 0) throw new AssertionError(Arrays.toString(need));
        }
        var shortfall = ZERO;
        for (var value : initial.values()) shortfall = shortfall.subtract(value.min(ZERO));
        if (!initial.equals(balance) || !shortfall.equals(TWO)) throw new AssertionError(shortfall);
        if (b.reservedBytes() != 0) throw new AssertionError("tree leak");
    }

    // Two isomorphic components use different key names and enumeration
    // orders. The third has identical stocks but requires another copy.
    private static void aliases(boolean interrupt, long writes) {
        var b = new PlanningBudget(0, 32_000, 32_000, writes, 4L << 20, () -> false, System::nanoTime);
        var balance = new HashMap<Integer, BigInteger>();
        try (var match = new CapturedStackMatching<>(balance, b)) {
            for (int part = 0; part < 3; part++) {
                int key = part * 2;
                balance.put(key, valueOf(5));
                balance.put(key + 1, TEN);
                for (int price = 2; price <= 3; price++) {
                    var options = new LinkedHashMap<Integer, BigInteger>();
                    options.put(key + part % 2, valueOf(price * (1 + part % 2)));
                    options.put(key + 1 - part % 2, valueOf(price * (2 - part % 2)));
                    var copies = part == 2 && price == 3 ? valueOf(3) : TWO;
                    if (!match.add(options.keySet(), ONE, copies, new HashMap<>(), options)) throw new AssertionError();
                }
            }
            boolean done = match.step();
            if (!interrupt) {
                while (!done) done = match.step();
                if (match.declined() != null) throw new AssertionError(match.declined());
                if (writes > 0 && b.cacheAccessWork() == 0 || b.searchWork() == 0 || b.compilationWork() == 0)
                    throw new AssertionError("component matching and physical debits shared an account");
                for (int key = 0; key < 4; key++)
                    if (balance.get(key).signum() != 0) throw new AssertionError(balance);
                if (!balance.get(4).equals(valueOf(-3)) || balance.get(5).signum() != 0)
                    throw new AssertionError(balance);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("replay leak");
    }

    public static void main(String[] args) {
        parallelStocks(false);
        parallelStocks(true);
        aliases(true, 8192);
        aliases(false, 8192);
        aliases(false, 0);
        stockFirst();
        for (var mode : GraphMode.values()) for (boolean reverse : List.of(false, true)) {
            for (int missing = 0; missing <= 2; missing++) order(mode, reverse, missing, false);
            order(mode, reverse, 2, true);
        }
        System.out.println("CapturedTerminalPricingTest passed");
    }
}
