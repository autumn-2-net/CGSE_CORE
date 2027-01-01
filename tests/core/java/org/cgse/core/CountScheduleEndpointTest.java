// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.valueOf;
import static org.cgse.core.CountPeriodPipelineTest.recipe;

/** A bound on one multiset must not reject recharging a depleted port. */
public final class CountScheduleEndpointTest {
    private static void check(boolean valid, String detail) {
        if (!valid) throw new AssertionError(detail);
    }

    private static void examine(List<GraphRecipe<String>> rules, Map<String, Long> stock,
                                Map<String, BigInteger> counts, boolean feasible) {
        var b = new PlanningBudget(0, 16_000, 16_000, 8192, 1L << 20, () -> false, System::nanoTime);
        var sizes = rules.stream().map(r -> counts.get(r.id())).toArray(BigInteger[]::new);
        try (var model = CountScheduleInput.fixed(rules, Map.of("T", valueOf(15)), stock, Set.of(), b);
             var work = CountSchedule.forFlow(model, sizes, b, false)) {
            while (!work.step()) b.charge(1);
            if (feasible) {
                check(work.result() == CountSchedule.Result.WITNESS, "lost a recharge");
                CountPeriodBoundaryTest.replay(work.witness(), rules, stock, counts);
            } else {
                check(work.result() == CountSchedule.Result.DEAD, "borrowed a future receipt");
                check(b.searchWork() < 3400, "enumerated a blocked suffix");
            }
        }
        check(b.reservedBytes() == 0, "endpoint reservation");
    }

    private static void lastRefund() {
        // At the end, reversing B can release at most two X from one Z
        // before the last C. Those two don't fund C's three X. One more
        // initial X suffices: (A, B, C, B) repeated fifteen times.
        var rules = new ArrayList<>(List.of(
                recipe("A", Map.of("R", 1L), Map.of("X", 1L, "Y", 2L)),
                recipe("B", Map.of("X", 2L, "Y", 1L), Map.of("Z", 1L)),
                recipe("C", Map.of("Z", 2L), Map.of("X", 3L, "T", 1L))));
        var counts = Map.of("A", valueOf(15), "B", valueOf(30), "C", valueOf(15));
        for (int p = 0; p < 6; p++) {
            examine(rules, Map.of("R", 15L, "Z", 1L), counts, false);
            examine(rules, Map.of("R", 15L, "Z", 1L, "X", 1L), counts, true);
            Collections.swap(rules, p % 2, p % 2 + 1);
        }
    }

    private static void recharge() {
        // The first consumer gets exactly one firing, then needs another X.
        // A single producer turn must wake the remaining copies, including
        // when the consumer has a gross requirement larger than its loss.
        var rules = List.of(recipe("take", Map.of("X", 3L), Map.of("X", 1L, "Y", 1L)),
                recipe("fill", Map.of("Y", 1L), Map.of("X", 2L, "T", 1L)),
                recipe("last", Map.of("Y", 1L), Map.of("L", 1L)));
        var counts = Map.of("take", valueOf(16), "fill", valueOf(15), "last", valueOf(1));
        examine(rules, Map.of("X", 3L), counts, true);
    }

    private static void secondReceipt() {
        // "spend" can fire once. An early refund funds just one more
        // firing. Neither gets the three Y needed to release the rest.
        // With three X we can pay spend/early/spend/spend/spend/late,
        // then spend twice more. Check the reverse direction as well.
        var counts = Map.of("spend", valueOf(6), "early", BigInteger.ONE, "late", BigInteger.ONE);
        for (boolean backwards : List.of(false, true)) {
            var rules = new ArrayList<>(backwards ? List.of(
                    recipe("spend", Map.of("Y", 1L), Map.of("X", 1L)),
                    recipe("early", Map.of("X", 1L), Map.of("Y", 1L)),
                    recipe("late", Map.of("X", 4L), Map.of("Y", 3L))) : List.of(
                    recipe("spend", Map.of("X", 1L), Map.of("Y", 1L)),
                    recipe("early", Map.of("Y", 1L), Map.of("X", 1L)),
                    recipe("late", Map.of("Y", 3L), Map.of("X", 4L))));
            for (int p = 0; p < 6; p++) {
                var sizes = rules.stream().map(r -> counts.get(r.id())).toArray(BigInteger[]::new);
                for (long extra = 0; extra <= 2; extra += 2) {
                    var stock = backwards ? Map.of("X", extra, "Y", 2L) : Map.of("X", 1L + extra);
                    var b = new PlanningBudget(0, 4_000, 4_000, 8192, 1L << 20, () -> false, System::nanoTime);
                    try (var model = CountScheduleInput.fixed(rules, Map.of(), stock, Set.of(), b);
                         var window = CountPeriodWindow.create(model, sizes, 6, BigInteger.ONE, b)) {
                        while (!window.step()) b.charge(1);
                        check(window.blockedEndpoint() == (extra == 0), "second receipt " + p + "/" + backwards);
                        if (extra > 0) {
                            check(window.result() != null, "funded word " + p + "/" + backwards);
                            CountPeriodBoundaryTest.replay(window.result(), rules, stock, counts);
                        }
                    }
                    check(b.reservedBytes() == 0, "period workspace leak");
                }
                Collections.swap(rules, p % 2, p % 2 + 1);
            }
        }
    }

    /** Enumerate all executable subsets. With unit multiplicity the
     * inventory of a subset is independent of the order that reached it. */
    private static boolean exhaustive(List<GraphRecipe<String>> rules, Map<String, Long> stock) {
        int size = 1 << rules.size();
        var states = new ArrayList<Map<String, Long>>(Collections.nCopies(size, null));
        states.set(0, stock);
        for (int mask = 0; mask < size; mask++) {
            var held = states.get(mask);
            if (held == null) continue;
            for (int i = 0; i < rules.size(); i++) {
                int next = mask | (1 << i);
                if (states.get(next) != null) continue;
                var rule = rules.get(i);
                if (!rule.inputs().entrySet().stream().allMatch(e -> held.getOrDefault(e.getKey(), 0L) >= e.getValue())) continue;
                var after = new HashMap<>(held);
                rule.inputs().forEach((k, v) -> after.merge(k, -v, Long::sum));
                rule.outputs().forEach((k, v) -> after.merge(k, v, Long::sum));
                states.set(next, after);
            }
        }
        return states.get(size - 1) != null;
    }

    private static void slicedOrders() {
        var random = new Random(73195);
        int paid = 0, blocked = 0;
        for (int trial = 0; trial < 128; trial++) {
            var rules = new ArrayList<GraphRecipe<String>>();
            var stock = new TreeMap<String, Long>();
            var counts = new LinkedHashMap<String, BigInteger>();
            var held = new HashMap<String, Long>();
            for (int i = 0; i < 5 + trial % 4; i++) {
                String key = "k" + random.nextInt(4), product = "k" + random.nextInt(4);
                long debit = 1 + random.nextInt(3), credit = 1 + random.nextInt(3);
                long due = Math.max(0, debit - held.getOrDefault(key, 0L));
                if (due > 0) stock.merge(key, due, Long::sum);
                held.merge(key, due - debit, Long::sum);
                held.merge(product, credit, Long::sum);
                var id = "p" + i;
                rules.add(recipe(id, Map.of(key, debit), Map.of(product, credit)));
                counts.put(id, BigInteger.ONE);
            }
            Collections.shuffle(rules, random);
            if ((trial & 1) != 0) stock.compute(stock.firstKey(), (k, v) -> v == 1 ? null : v - 1);
            boolean feasible = exhaustive(rules, stock);
            if (feasible) paid++; else blocked++;
            for (int slice : new int[]{1, 31, 10000}) {
                var b = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime);
                var sizes = rules.stream().map(r -> BigInteger.ONE).toArray(BigInteger[]::new);
                try (var model = CountScheduleInput.fixed(rules, Map.of(), stock, Set.of(), b);
                     var schedule = new CountSchedule<>(model, sizes, b)) {
                    CountFrontierChecks.finish(b, slice, schedule::step);
                    var expected = feasible ? CountSchedule.Result.WITNESS : CountSchedule.Result.DEAD;
                    check(schedule.result() == expected, trial + "/" + slice + " expected " + expected + ", got " + schedule.result());
                    if (feasible) CountPeriodBoundaryTest.replay(schedule.witness(), rules, stock, counts);
                }
                check(b.reservedBytes() == 0, "suspended order leaked");
            }
        }
        check(paid >= 64 && blocked > 0, "no mixed coverage");
    }

    public static void main(String[] args) {
        slicedOrders();
        lastRefund();
        recharge();
        secondReceipt();
        System.out.println("CountScheduleEndpointTest passed");
    }
}
