// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** All entries are checked, finite, distinct direct purchases of a single item. */
public final class ArchiveSwapTest {
    private static GraphPlan<String> buy(String key) {
        return buy(key, 1);
    }

    private static GraphPlan<String> buy(String key, int quantity) {
        String id = key + quantity;
        var r = new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, quantity)), Map.of("T", 1L));
        var p = new GraphPlan<>("T", 1, false, new PlanStep.Batch(id, 1), Map.of(id, r),
                r.inputs(), Map.of(), r.inputs(), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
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
            if (!seen.add(key) || !item.status().conditionalPreview() || !item.alternatives().isEmpty())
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
            case "copy" -> y.reportedInDomain(y.status(), 1, 1);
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

    private static void reviewed(boolean compared, boolean reverse) {
        var leader = buy("X");
        var prior = new ArrayList<GraphPlan<String>>();
        for (int i = 0; i < 17; i++) prior.add(buy("K" + i, 2));
        if (reverse) Collections.reverse(prior);
        var head = compared ? leader.comparedAlternatives(ReceiptOptions.copy(prior)) : leader.withAlternatives(prior);
        var better = buy("K9");
        var fresh = buy("Y");
        var incoming = better.withAlternatives(List.of(buy("unregistered"), fresh));
        var rows = new ArrayList<GraphRecipe<String>>();
        for (var p : prior) rows.addAll(p.recipes().values());
        for (var p : List.of(leader, better, fresh)) rows.addAll(p.recipes().values());
        var b = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        try (var join = new RefillPublication<>(head, incoming, b)) {
            join.review(new RefillWitnessCheck<>(new GraphCompiler<>(rows), Map.of(), Set.of(),
                    Map.of(), Set.of(), true, b), p -> p == head);
            long k9 = 2;
            boolean done = false;
            do {
                var offer = join.result();
                var seen = new TreeMap<String, Long>();
                for (var item : offer.alternatives()) {
                    var bill = item.missing().entrySet().iterator().next();
                    seen.merge(bill.getKey(), bill.getValue(), Math::min);
                    PlanVerifier.verify(item.fundedForVerification());
                }
                if (seen.containsKey("unregistered")) throw new AssertionError("Unverified import");
                for (int i = 0; i < 17; i++)
                    if (!seen.containsKey("K" + i)) throw new AssertionError("Lost prior option " + i);
                if (seen.get("K9") > k9) throw new AssertionError("Lost improved payment");
                k9 = seen.get("K9");
                if (done) {
                    if (k9 != 1 || !offer.alternativesCompared() || !seen.containsKey("Y")
                            || offer.alternatives().size() != 18) throw new AssertionError("Incomplete merge");
                    break;
                }
                done = join.step();
            } while (true);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Review leaked");
    }

    public static void main(String[] args) {
        for (boolean compared : List.of(true, false))
            for (boolean reverse : List.of(true, false)) reviewed(compared, reverse);
        for (String mode : args.length == 0 ? "reselect copy previous adding merge".split(" ") : args)
            run(mode);
    }
}
