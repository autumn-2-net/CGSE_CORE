// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

/** Recover the same physical order from a rejected priced balance and a fixed raw invoice. */
public final class CapturedRefillFrontierTest {
    private static Input<String> slot(Random random, String keys) {
        var choices = new ArrayList<Candidate<String>>();
        for (String key : keys.split("")) choices.add(new Candidate<>(new Amount<>(key, 1), null, false));
        if (random != null) Collections.shuffle(choices, random);
        return new Input<>(1, choices, InputMode.INDIVISIBLE);
    }

    private static CapturedCatalog.Entry<String> row(String id, List<Input<String>> slots, String products) {
        var out = new LinkedHashMap<String, Long>();
        for (String key : products.split("")) out.merge(key, 1L, Long::sum);
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(slots,
                out.entrySet().stream().map(e -> new Amount<>(e.getKey(), e.getValue())).toList(), false, false));
    }

    private record Cost(long search, long compilation) {}

    private static Cost solve(int order, int n, int gaps, int slice) throws Exception {
        // P(A,D), Q, P(C,E), R, [F -> A], P(B,B) restores A and D.
        // Every T consumes one X and Y (directly or through J and K).
        // Replacing one missing unit in either chain is necessary and sufficient.
        var random = order == 2 ? new Random(41) : null;
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        entries.add(row("P", List.of(slot(random, "ABC"), slot(random, "DBE"),
                slot(random, order == 0 ? "X" : "J"), slot(random, order == 0 ? "Y" : "K")), "UT"));
        entries.add(row("Q", List.of(slot(random, "U")), "CEBV"));
        entries.add(row("R", List.of(slot(random, "U"), slot(random, "V"), slot(random, "B")),
                order == 2 ? "BBFD" : "BBAD"));
        if (order > 0) {
            entries.add(row("X", List.of(slot(random, "X")), "J"));
            entries.add(row("Y", List.of(slot(random, "Y")), "K"));
        }
        if (order == 2) {
            entries.add(row("H", List.of(slot(random, "F")), "A"));
            Collections.shuffle(entries, random);
        }

        var stock = new LinkedHashMap<String, Long>();
        stock.put("A", 1L);
        stock.put("D", 1L);
        stock.put("X", n - (gaps >= 1 ? 1L : 0L));
        stock.put("Y", n - (gaps >= 2 ? 1L : 0L));
        var budget = new PlanningBudget(0, 100_000, 100_000, 8192, 64L << 20,
                () -> false, System::nanoTime, true);
        var work = new CapturedCatalog<>(entries).begin("T", n, stock, false, true, budget)
                .graphMode(GraphMode.FULL).conditionalPreviews(true);
        if (slice == 0) {
            try (work) { while (!work.step()) {} }
        } else {
            try (var scheduler = new PlanningScheduler(1, 1, slice, 1_000_000_000L)) {
                scheduler.submit(work, budget).get();
                if (scheduler.slices() < 2) throw new AssertionError("missing continuation");
            }
        }
        var plan = work.result().plan();
        Map<String, Long> expected = switch (gaps) {
            case 0 -> Map.of();
            case 1 -> Map.of("X", 1L);
            default -> Map.of("X", 1L, "Y", 1L);
        };
        if (plan.feasible() != expected.isEmpty() || !plan.missing().equals(expected))
            throw new AssertionError(order + "/" + gaps + " got " + plan.result() + plan.missing());
        var claims = NextBindingSessionTest.replay(work, GraphMode.FULL).checked();
        if (claims.contains(CapturedProof.Claim.ORIGINAL_INFEASIBLE) != (gaps > 0))
            throw new AssertionError("unverified shortage " + claims);
        if (budget.reservedBytes() != 0) throw new AssertionError("workspace leak");
        return new Cost(budget.searchWork(), budget.compilationWork());
    }

    public static void main(String[] args) throws Exception {
        for (int order = 0; order < 3; order++) for (int gaps = 0; gaps <= 2; gaps++) {
            int n = order == 1 ? 9 : 24;
            var cost = solve(order, n, gaps, 0);
            if (!cost.equals(solve(order, n, gaps, 1))) throw new AssertionError("slice-dependent cost");
        }
    }
}
