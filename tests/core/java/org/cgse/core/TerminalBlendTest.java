// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** Physical one-use lots. A goal of d consumes exactly d gas and 2d dust. */
public final class TerminalBlendTest {
    private static void check(boolean ok, Object detail) {
        if (!ok) throw new AssertionError(detail);
    }

    private static GraphRecipe<String> lot(int i, long unit) {
        long count = unit * (3 + i % 13);
        return new GraphRecipe<>("p" + i, "p" + i, List.of(
                new GraphRecipe.Slot<>("token" + i, 1L),
                new GraphRecipe.Slot<>("gas", count),
                new GraphRecipe.Slot<>("dust", count * 2),
                new GraphRecipe.Slot<>("heat", 1 + i % 5)), Map.of("out", count));
    }

    private static CapturedCatalog.Entry<String> capture(GraphRecipe<String> rule) {
        List<Input<String>> inputs = new ArrayList<>();
        rule.inputs().forEach((k, n) -> inputs.add(new Input<>(1,
                List.of(new Candidate<>(new Amount<>(k, n), null, false)))));
        return new CapturedCatalog.Entry<>(rule.id(), rule.id(), new CapturedRecipe<>(inputs,
                List.of(new Amount<>("out", rule.outputs().get("out"))), false, false));
    }

    private static void mix(long unit, int permutation, int cut, boolean captured) {
        var stock = new LinkedHashMap<String, Long>();
        var rules = new ArrayList<GraphRecipe<String>>();
        long count = 0;
        for (int i = 0; i < 96; i++) {
            var lot = lot(i, unit);
            rules.add(lot);
            stock.put("token" + i, 1L);
            if (i % 2 == 0) count += lot.outputs().get("out");
        }
        Collections.shuffle(rules, new Random(permutation));
        stock.put("gas", count - (cut > 0 ? 1 : 0));
        stock.put("dust", 2 * count - (cut > 1 ? 1 : 0));
        stock.put("heat", 480L);
        var b = new PlanningBudget(0, 200_000, 200_000, 8192, 16L << 20, () -> false, System::nanoTime);
        GraphPlan<String> plan;
        if (captured) {
            var domain = new CapturedCatalog<>(rules.stream().map(TerminalBlendTest::capture).toList());
            try (var work = domain.begin("out", count, stock, false, true, b).graphMode(GraphMode.FULL)) {
                while (!work.step()) {}
                plan = work.result().plan();
            }
        } else {
            try (var series = new SeriesBatchAllocation<>(new GraphCompiler<>(rules), "out", count, stock,
                    Map.of(), Set.of(), true, false, b, System.nanoTime())) {
                while (!series.step()) {}
                plan = series.result();
                check(series.minimumShortfall() == (cut > 0), "Missed debit bound");
            }
        }
        check(b.reservedBytes() == 0, "Leaked mix credit");
        Map<String, Long> bill = switch (cut) {
            case 0 -> Map.of();
            case 1 -> Map.of("gas", 1L);
            default -> Map.of("gas", 1L, "dust", 1L);
        };
        check(plan != null && plan.status().executable() == (cut == 0) && bill.equals(plan.missing()),
                List.of(captured, permutation, cut, b.diagnostics(), plan == null ? "none" : plan.missing()));
        var paid = new GraphPlan<>("out", count, false, plan.steps(), plan.recipes(), plan.initialExact(),
                plan.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(paid);
        check(paid.initialExact().get("gas").equals(BigInteger.valueOf(count)), paid.initialExact());
        paid.initialExact().forEach((k, n) -> check(n.compareTo(BigInteger.valueOf(
                stock.getOrDefault(k, 0L) + bill.getOrDefault(k, 0L))) <= 0, k));
    }

    public static void main(String[] args) {
        for (var captured : new boolean[]{false, true}) for (int i = 0; i < 4; i++)
            for (int cut = 0; cut <= 2; cut++) mix(i % 2 == 0 ? 1 : 1L << 38, i + 11, cut, captured);
        System.out.println("Shared terminal capacities passed");
    }
}
