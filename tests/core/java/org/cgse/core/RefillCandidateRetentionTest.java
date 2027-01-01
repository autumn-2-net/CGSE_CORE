// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Complete supply witnesses remain available across primary refinement stages.
 * The default run checks MINIMAL without metrics and both STOCK bounds with metrics.
 * --pending-quality-262 and --pending-quality-446 isolate each STOCK case
 * with metrics off, preserving the original command-line checks.
 */
public final class RefillCandidateRetentionTest {
    private static void check(boolean okay, String reason) { if (!okay) throw new AssertionError(reason); }
    private static Map<String, Long> m(Object... values) {
        var result = new LinkedHashMap<String, Long>();
        for (int i = 0; i < values.length; i += 2) result.put((String) values[i], ((Number) values[i + 1]).longValue());
        return result;
    }
    private static GraphRecipe<String> r(String id, Map<String, Long> in, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, in.entrySet().stream().map(e -> new GraphRecipe.Slot<>(e.getKey(), e.getValue())).toList(), out);
    }
    private static void physical(GraphPlan<String> plan, Map<String, Long> stock, Map<String, Long> explicitSeeds) {
        var expected = new LinkedHashMap<String, BigInteger>();
        plan.initialExact().forEach((key, count) -> {
            var gap = count.subtract(BigInteger.valueOf(stock.getOrDefault(key, 0L)));
            if (gap.signum() > 0) expected.put(key, gap);
        });
        check(plan.missingExact().equals(expected), "Bill does not match actual stock: " + plan.missingExact());
        var summary = SequenceSummary.of(plan.steps(), plan.recipes());
        check(summary.delta(plan.target()).compareTo(BigInteger.valueOf(plan.amount())) >= 0, "Target loan replaced production");
        PlanVerifier.verify(new GraphPlan<>(plan.target(), plan.amount(), plan.preserveSeeds(), plan.steps(), plan.recipes(),
                plan.initialExact(), plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0));
        explicitSeeds.forEach((key, count) -> check(plan.initialExact().getOrDefault(key, BigInteger.ZERO)
                .add(summary.delta(key)).compareTo(BigInteger.valueOf(count).add(key.equals(plan.target()) ?
                        BigInteger.valueOf(plan.amount()) : BigInteger.ZERO)) >= 0, "Explicit final reserve lost: " + key));
        for (var alternative : plan.alternatives()) physical(alternative, stock, explicitSeeds);
    }
    private static void run(String name, List<GraphRecipe<String>> recipes, Map<String, Long> stock, long maximumPurchase,
                            CatalystPolicy policy, boolean metrics) {
        var seeds = Map.<String, Long>of();
        var budget = new PlanningBudget(0, 131072, 131072, 8192, 16L << 20, () -> false, System::nanoTime);
        if (metrics) budget.enableMetrics();
        var work = new GraphPlanningWork<>(new GraphCompiler<>(recipes), "k0", 6, stock,
                Set.of(), seeds, true, true, budget, GraphMode.FULL).catalysts(policy);
        try {
            while (!work.step()) {}
            var plan = work.result();
            physical(plan, stock, seeds);
            check(plan.status().executable() || !plan.missingExact().isEmpty(), name + " lost complete supply candidate");
            for (var entry : plan.missingExact().entrySet())
                check(entry.getKey().equals("k5") && entry.getValue().compareTo(BigInteger.valueOf(maximumPurchase)) <= 0,
                        name + " discarded a better complete bill: " + plan.missingExact());
        } finally { work.close(); }
        check(budget.reservedBytes() == 0, name + " retained candidate workspace leaked");
    }
    public static void main(String[] args) {
        if (args.length == 0) {
            case446(CatalystPolicy.MINIMAL, false);
            case262(true);
            case446(CatalystPolicy.STOCK, true);
        } else if (args.length == 1 && args[0].equals("--pending-quality-262")) {
            case262(false);
        } else if (args.length == 1 && args[0].equals("--pending-quality-446")) {
            case446(CatalystPolicy.STOCK, false);
        } else {
            throw new IllegalArgumentException("Expected --pending-quality-262, --pending-quality-446 or no arguments");
        }
        System.out.println("RefillCandidateRetentionTest PASS " +
                (args.length == 0 ? "MINIMAL and STOCK 262/446" : args[0]));
    }

    private static void case262(boolean metrics) {
        run("STOCK quality 262: cyclic prefix refinement", List.of(
                r("r0", m("k1", 3, "k2", 2), m("k0", 1)),
                r("r1", m("k3", 2, "k0", 1), m("k0", 1, "k2", 1)),
                r("r2", m("k4", 3, "k1", 3), m("k3", 3, "k2", 1)),
                r("r3", m("k2", 1, "k0", 1), m("k3", 1, "k2", 1)),
                r("r4", m("k1", 2), m("k4", 2, "k5", 2)),
                r("r5", m("k2", 1), m("k3", 5)),
                r("r6", m("k4", 3), m("k4", 1)),
                r("r7", m("k5", 3, "k3", 3), m("k1", 2))),
                m("k0", 7, "k1", 0, "k2", 1, "k3", 5, "k4", 5, "k5", 5), 25, CatalystPolicy.STOCK, metrics);
    }

    private static void case446(CatalystPolicy policy, boolean metrics) {
        run(policy == CatalystPolicy.STOCK ? "STOCK quality 446" : "MINIMAL earlier manufacturing candidate", List.of(
                r("r0", m("k2", 1), m("k1", 2, "k3", 2)),
                r("r1", m("k0", 3, "k1", 3), m("k4", 3, "k0", 3)),
                r("r2", m("k5", 2, "k3", 1), m("k0", 1)),
                r("r3", m("k1", 2), m("k2", 3)),
                r("r4", m("k4", 3, "k5", 1), m("k1", 5)),
                r("r5", m("k0", 2, "k1", 1), m("k2", 3, "k1", 1)),
                r("r6", m("k1", 1), m("k3", 1)),
                r("r7", m("k4", 2), m("k4", 2, "k3", 1))),
                m("k0", 7, "k1", 5, "k2", 0, "k3", 1, "k4", 4, "k5", 1), 11,
                policy, metrics);
    }
}
