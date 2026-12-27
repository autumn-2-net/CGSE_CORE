// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** All entries are checked, finite, distinct direct purchases of a single item. */
public final class ArchiveSwapTest {
    private static GraphPlan<String> buy(String key) {
        var r = new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, 1)), Map.of("T", 1L));
        var p = new GraphPlan<>("T", 1, false, new PlanStep.Batch(key, 1), Map.of(key, r),
                r.inputs(), Map.of(), r.inputs(), GraphPlan.Result.INCOMPLETE_MODEL, 0, 0);
        PlanVerifier.verify(p.fundedForVerification());
        return p;
    }

    private static void expect(GraphPlan<String> plan, Set<String> expected) {
        var seen = new HashSet<String>();
        var flat = new ArrayList<>(plan.alternatives());
        flat.add(plan.withAlternatives(List.of()));
        for (var item : flat) {
            PlanVerifier.verify(item.fundedForVerification());
            var key = item.missingExact().keySet().iterator().next();
            if (!seen.add(key) || !item.conditionalPreview() || !item.alternatives().isEmpty())
                throw new AssertionError("Duplicated, nested or upgraded option " + key);
        }
        if (!seen.equals(expected)) throw new AssertionError("Got " + seen + " expected " + expected);
    }

    private static void run(String mode) {
        var x = buy("X");
        var y = buy("Y");
        var z = buy("Z");
        var b = new PlanningBudget(0, 100000, 1L << 20, () -> false, System::nanoTime);
        var old = x.withAlternatives(List.of(y));
        var promoted = switch (mode) {
            case "reselect" -> y;
            case "copy" -> y.reportedInDomain(y.result(), 1, 1);
            case "previous" -> x;
            case "adding" -> z;
            case "merge" -> z.withAlternatives(List.of(buy("W")));
            default -> throw new AssertionError(mode);
        };
        var expected = switch (mode) {
            case "adding" -> Set.of("X","Y","Z");
            case "merge" -> Set.of("X","Y","Z","W");
            default -> Set.of("X","Y");
        };
        try (var join = RefillPublication.merge(old, promoted, promoted, b)) {
            do {
                long before = b.nodes();
                expect(join.result(), expected);
                if (b.nodes() != before) throw new AssertionError("Consumption during publication");
            } while (!join.step());
            expect(join.result(), expected);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Memory leak");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "reselect copy previous adding merge".split(" ") : args)
            run(mode);
    }
}
