// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A paid incumbent cannot justify dropping a strictly better fixed firing word mid-check. */
public final class CountSupplyAlternativeSettlementTest {
    public static void main(String[] args) {
        if (args.length == 0 || args[0].equals("replay")) outerWindow();
        if (args.length == 0 || args[0].equals("assembly")) childWindow();
        System.out.println("CountSupplyAlternativeSettlementTest PASS");
    }

    private static void outerWindow() {
        // 14 direct, 24 conversion, 15 goals spend exactly 419 R and 124 Q.
        // The expensive equivalent input route cannot improve this zero bill.
        var rules = new ArrayList<GraphRecipe<String>>();
        var pair = new LinkedHashMap<String, Long>();
        pair.put("A", 10L);
        pair.put("B", 13L);
        rules.add(rule("direct", pair, slot("R", 16), slot("Q", 2)));
        rules.add(rule("convert", Map.of("A", 10L), slot("B", 4), slot("R", 5), slot("Q", 4)));
        rules.add(rule("goal", Map.of("Y000", 1L), slot("A", 25), slot("B", 5), slot("R", 5)));
        rules.add(rule("other", pair, slot("R", 23), slot("Q", 2)));
        for (int i = 0; i < 600; i++)
            rules.add(rule("push" + i, Map.of(i == 599 ? "T" : relay(i + 1), 1L), slot(relay(i), 1)));
        for (int work : new int[]{1_420_000, 1_440_000, 2_800_000})
            check(rules, 15, Map.of("R", 419L, "Q", 228L), work, Map.of());
    }

    private static String relay(int i) { return "Y" + Integer.toString(1000 + i).substring(1); }

    private static void childWindow() {
        // Each goal consumes 21 A. Every 3 A costs at least 7 R.
        // 126 direct batches attain that bound and restore Z0 every time.
        // The two final operations cost another 18*6 R. Total 990, short one.
        var rules = new ArrayList<GraphRecipe<String>>();
        for (int i = 449; i >= 0; i--)
            rules.add(rule("z" + i, Map.of("Z" + (i + 1), 1L), slot("Z" + i, 1)));
        rules.add(rule("goal", Map.of("T", 1L), slot("L", 1), slot("P", 1)));
        rules.add(rule("right", Map.of("P", 1L), slot("A", 11), slot("R", 5)));
        rules.add(rule("left", Map.of("L", 1L), slot("A", 10), slot("B", 12), slot("R", 1)));
        rules.add(rule("convert", Map.of("A", 1L), slot("B", 2), slot("R", 12), slot("Q", 1)));
        var outputs = new LinkedHashMap<String, Long>();
        outputs.put("A", 3L);
        outputs.put("B", 14L);
        outputs.put("Z0", 1L);
        rules.add(rule("direct", outputs, slot("R", 7), slot("Z450", 1)));
        for (int work : new int[]{1_000_000, 1_100_000, 2_000_000})
            check(rules, 18, Map.of("R", 989L, "Q", 378L, "Z0", 1L), work, Map.of("R", BigInteger.ONE));
    }

    private static void check(List<GraphRecipe<String>> rules, int amount, Map<String, Long> stock, int work,
                              Map<String, BigInteger> expected) {
        var budget = new PlanningBudget(0, work, 32L << 20, () -> false, System::nanoTime);
        try (var arm = new CountSupplySearch<>(new GraphCompiler<>(rules), "T", amount, stock,
                Set.of(), true, budget, System.nanoTime())) {
            while (!arm.step()) {}
            var plan = Objects.requireNonNull(arm.result());
            if (!plan.missingExact().equals(expected) || plan.status().executable() != expected.isEmpty() ||
                    arm.blocked() != !expected.isEmpty() || budget.searchWork() > work)
                throw new AssertionError("At " + work + " got " + plan.missingExact());
            var funded = plan.status().executable() ? plan : plan.fundedForVerification();
            PlanVerifier.verify(funded);
            PlanVerifier.verifyRuntimeInventory(funded);
            var word = SequenceSummary.of(plan.steps(), plan.recipes());
            if (!word.delta("T").equals(BigInteger.valueOf(amount)) || word.delta("Z0").signum() != 0)
                throw new AssertionError("Bad delivery or restart");
            var need = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", amount, plan.seeds());
            need.forEach((key, n) -> {
                var available = BigInteger.valueOf(stock.getOrDefault(key, 0L)).add(expected.getOrDefault(key, BigInteger.ZERO));
                if (n.compareTo(available) > 0) throw new AssertionError("Unfunded " + key);
            });
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked physical replay");
    }

    private static GraphRecipe.Slot<String> slot(String key, int amount) { return new GraphRecipe.Slot<>(key, amount); }

    @SafeVarargs
    private static GraphRecipe<String> rule(String id, Map<String, Long> outputs, GraphRecipe.Slot<String>... slots) {
        return new GraphRecipe<>(id, "p" + id, List.of(slots), outputs);
    }
}
