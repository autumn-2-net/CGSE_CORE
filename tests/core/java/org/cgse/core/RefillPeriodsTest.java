// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.cgse.core.CapturedRecipe.*;

/** One circulating container pool. The first delivery needs a whole lot even
 * if every later one can reuse the same containers. Check both physical cuts. */
public final class RefillPeriodsTest {
    private static final String START = "shell", END = "filled", TARGET = "order";

    private static GraphRecipe<String> rule(String id, String input, long quantity, boolean extra,
                                            Map<String, Long> products) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        slots.add(new GraphRecipe.Slot<>(input, quantity));
        if (extra) slots.add(new GraphRecipe.Slot<>("fuel", 1));
        return new GraphRecipe<>(id, id, slots, products);
    }

    private static List<GraphRecipe<String>> model(int links, long lot, boolean fuel, boolean wrapped, long lost) {
        var rules = new ArrayList<GraphRecipe<String>>();
        var from = START;
        for (int i = 1; i <= links; i++) {
            var to = i == links ? END : "stage" + i;
            rules.add(rule("prepare" + i, from, 1, fuel, Map.of(to, 1L)));
            from = to;
        }
        rules.add(rule("deliver", END, lot, false, Map.of(wrapped ? "product" : TARGET, 1L, START, lot - lost)));
        if (wrapped) {
            rules.add(rule("supply", "fuel source", 1, false, Map.of("fuel", 7L)));
            rules.add(rule("pack", "product", 1000, false, Map.of(TARGET, 1L)));
        }
        return rules;
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 8192, 32L << 20, () -> false, System::nanoTime);
    }

    static CapturedCatalog<String> capture(List<GraphRecipe<String>> rules) {
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        for (var r : rules) {
            var inputs = r.slots().stream().map(s -> new Input<>(1,
                    List.of(new Candidate<>(new Amount<>(s.key(), s.amount()), null, false)))).toList();
            var outputs = r.outputs().entrySet().stream().map(e -> new Amount<>(e.getKey(), e.getValue())).toList();
            entries.add(new CapturedCatalog.Entry<>(r.id(), r.binding(), new CapturedRecipe<>(inputs, outputs, true, false)));
        }
        return new CapturedCatalog<>(entries);
    }

    private static GraphPlan<String> request(List<GraphRecipe<String>> rules, long amount,
                                              Map<String, Long> stock, boolean preserve, PlanningBudget b) throws Exception {
        var job = new RequestPlanningWork<>(null, capture(rules), TARGET, amount, stock, Set.of(),
                null, preserve, false, "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, b, () -> false, p -> {});
        try (var scheduler = new PlanningScheduler(2, 1, 64, 2_000_000)) {
            var plan = scheduler.submit(job, b).get(30, TimeUnit.SECONDS);
            if (job.fallbackMode()) throw new AssertionError("Lost primary bill");
            return plan;
        }
    }

    private static void verify(GraphPlan<String> p, Map<String, Long> stock) {
        var gaps = new HashMap<String, BigInteger>();
        p.initialExact().forEach((key, count) -> {
            var gap = count.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
            if (gap.signum() > 0) gaps.put(key, gap);
        });
        if (!p.missingExact().equals(gaps) || p.status().executable() != gaps.isEmpty()) throw new AssertionError(p.status());
        var paid = p.status().executable() ? p : p.fundedForVerification();
        PlanVerifier.verify(paid);
        PlanVerifier.verifyRuntimeInventory(paid);
    }

    private static void check(int links, long lot, long have, boolean fuel, boolean wrapped,
                              boolean preserve, boolean reverse, boolean captured, long amount) throws Exception {
        var rules = model(links, lot, fuel, wrapped, 0);
        if (reverse) Collections.reverse(rules);
        var stock = new LinkedHashMap<String, Long>();
        if (have > 0) stock.put(START, have);
        if (fuel) stock.put(wrapped ? "fuel source" : "fuel", Long.MAX_VALUE);
        var b = budget();
        var p = captured ? request(rules, amount, stock, preserve, b) :
                new GraphPlanner<>(new GraphCompiler<>(rules)).plan(TARGET, amount, stock, preserve, true, b);
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
        var expected = have >= lot ? Map.of() : Map.of(START, BigInteger.valueOf(lot - have));
        if (!expected.equals(p.missingExact()) || (have >= lot) != p.status().executable())
            throw new AssertionError(expected + " vs " + p.status() + " " + p.missingExact() + " " + p.steps());
        verify(p, stock);
        boolean exchange = false;
        for (var alt : p.alternatives()) {
            verify(alt, stock);
            if (alt.missingExact().equals(Map.of(END, BigInteger.valueOf(lot)))) exchange = true;
        }
        if (have == 0 && links == 1 && !wrapped && !exchange) throw new AssertionError("Lost the other opening");
    }

    private static void uneven(boolean reverse, boolean captured) throws Exception {
        // Transfers of 2, withdrawals of 3. Six products do not require
        // six empty shells. With three only, the first withdrawal is impossible.
        var a = rule("prepare", START, 2, false, Map.of(END, 2L));
        var b = rule("deliver", END, 3, false, Map.of(TARGET, 1L, START, 3L));
        var rules = reverse ? List.of(b, a) : List.of(a, b);
        var limit = budget();
        var plan = captured ? request(rules, 6, Map.of(), false, limit) :
                new GraphPlanner<>(new GraphCompiler<>(rules)).plan(TARGET, 6, Map.of(), false, true, limit);
        verify(plan, Map.of());
        boolean attained = plan.missingExact().equals(Map.of(START, BigInteger.valueOf(4)));
        for (var option : plan.alternatives()) {
            verify(option, Map.of());
            attained |= option.missingExact().equals(Map.of(START, BigInteger.valueOf(4)));
        }
        if (!attained || limit.reservedBytes() != 0) throw new AssertionError(plan.missingExact());
    }

    private static void nonRenewable() {
        var compiler = new GraphCompiler<>(model(1, 3, false, false, 1));
        var b = budget();
        // Losing one container at each delivery requires 19 losses plus
        // the last lot, and at least four left over under the explicit goal.
        var work = new GraphPlanningWork<>(compiler, TARGET, 20, Map.of(), Set.of(), Map.of(START, 4L), true, true, b);
        var p = PlanRetention.solve(work, b);
        verify(p, Map.of());
        if (p.seeds().getOrDefault(START, 0L) < 4 ||
                p.missingExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add).longValueExact() < 24)
            throw new AssertionError("Underpaid loss or mandatory inventory " + p.missingExact());
    }

    public static void main(String[] args) throws Exception {
        for (boolean preserve : List.of(true, false))
            for (boolean reverse : List.of(true, false))
                for (boolean captured : List.of(true, false)) {
                    for (long have = 0; have <= 2; have++) {
                        check(1, 2, have, false, false, preserve, reverse, captured, 1000);
                        check(1, 2, have, true, false, preserve, reverse, captured, 1000);
                    }
                    check(3, 3, 0, true, false, preserve, reverse, captured, 157);
                    check(1, 2, 0, true, true, preserve, reverse, captured, 1);
                    check(1, 2, 0, false, false, preserve, reverse, captured, Long.MAX_VALUE);
                    if (!preserve) uneven(reverse, captured);
                }
        nonRenewable();
    }
}
