// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Incomparable raw purchases must remain queryable after choosing a primary. */
public final class RefillLotExchangeTest {
    private static final List<String> KEYS = List.of("gas", "dust", "fluid", "ore", "rod", "plate");

    private static void run(int width, long unit, int order, boolean complete) {
        var rows = new ArrayList<GraphRecipe<String>>();
        var prices = new LinkedHashMap<String, Long>();
        var stock = new HashMap<String, Long>();
        long lots = 1;
        for (int i = 0; i < width; i++) {
            var key = KEYS.get(i);
            long price = i == 2 ? 17 * unit : i + 1;
            prices.put(key, price);
            long held = i == 2 ? 4 : i % 3;
            lots += held;
            stock.put(key, held * price);
            rows.add(new GraphRecipe<>("make-" + key, key, List.of(new GraphRecipe.Slot<>(key, price)), Map.of("G", 3L)));
        }
        Collections.rotate(rows, order);
        if ((order & 1) != 0) Collections.reverse(rows);
        long amount = lots * 3 - 2;
        var b = new PlanningBudget(0, 1_000_000, 64L << 20, () -> false, System::nanoTime);
        var gp = new GraphPlanningWork<>(new GraphCompiler<>(rows), "G", amount, stock, false, true, b).missingPreview(true);
        if (complete) gp.exploreRefillAllocations();
        var remaining = new HashSet<Map<String, Long>>();
        prices.forEach((key, price) -> remaining.add(Map.of(key, price)));
        var openings = new HashSet<Map<String, Long>>();
        try {
            while (!gp.step()) {}
            var p = gp.result();
            if (p.alternativesLimited() || gp.latest().plan() != p)
                throw new AssertionError("unexpected interruption or stale event");
            // Any single-key solution needs at least one lot. One lot of
            // fluid is the unique smallest fraction of current stock.
            if (!p.missing().equals(Map.of("fluid", prices.get("fluid"))))
                throw new AssertionError(width + " " + order + " " + unit + " " + p.missing());
            for (var option : OpeningLifecycle.options(p)) {
                PlanVerifier.verify(option.fundedForVerification());
                var charged = new HashMap<String, Long>();
                long batches = 0;
                for (var e : option.initial().entrySet()) {
                    String key = e.getKey();
                    long used = e.getValue(), price = prices.get(key);
                    if (used % price != 0) throw new AssertionError("split a lot");
                    batches += used / price;
                    if (used > stock.get(key)) charged.put(key, used - stock.get(key));
                }
                if (option.amount() != amount || batches != lots || !charged.equals(option.missing()) ||
                        !openings.add(option.initial())) throw new AssertionError("invalid lot receipt " + option.initial());
                remaining.remove(charged);
            }
            if (!remaining.isEmpty()) throw new AssertionError("lost minimum purchases " + remaining);
            // The three-dimensional simplex has (n+1)(n+2)/2 integer
            // openings. Every profile was checked for validity and uniqueness.
            if (complete && openings.size() != (lots + 1) * (lots + 2) / 2)
                throw new AssertionError("missing openings " + openings.size());
        } finally {
            gp.close();
            if (b.reservedBytes() != 0) throw new AssertionError("leaked workspace");
        }
    }

    public static void main(String[] args) {
        for (long scale : new long[]{1, 1_000_000}) for (int order = 0; order < KEYS.size(); order++) {
            run(3, scale, order, true);
            run(KEYS.size(), scale, order, false);
        }
    }
}
