// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** A move can produce B or C from A. Each physical conversion preserves
 * the sum A+B+C until an entire growing lot can be paid simultaneously. */
public final class CapturedStartupPriceTest {
    private static CapturedRecipe.Input<String> slot(long n, String... keys) {
        return new CapturedRecipe.Input<>(1, Arrays.stream(keys).map(k -> new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>(k, n), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> producer(String id, List<CapturedRecipe.Input<String>> inputs, String out, long n) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs, List.of(new CapturedRecipe.Amount<>(out, n)), true, false));
    }

    private static void check(String name, int slots, boolean reverse, boolean ready) {
        boolean terminal = name.equals("terminal"), split = name.equals("choice"), mixed = name.equals("mixed");
        boolean joined = name.equals("joint");
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        var sources = new LinkedHashMap<String, List<Integer>>();
        // Each move consumes one token. Choices of raw ingredients do not change this.
        for (String key : List.of("B", "C")) {
            sources.put(key, List.of(entries.size()));
            var inputs = new ArrayList<>(List.of(slot(1, "A")));
            if (split) inputs.add(slot(1, "ore", "dust"));
            entries.add(producer("move" + key, inputs, key, 1));
        }
        var inputs = new ArrayList<CapturedRecipe.Input<String>>();
        var port = reverse ? slot(1, "C", "B") : slot(1, "B", "C");
        if (mixed) inputs.add(new CapturedRecipe.Input<>(slots, port.candidates(), CapturedRecipe.InputMode.MIXED));
        else for (int i = 0; i < slots; i++) inputs.add(port);
        if (joined) inputs.add(slot(1, "A"));
        int lot = slots + (joined ? 1 : 0);
        sources.put("A", List.of(entries.size()));
        entries.add(producer("grow", inputs, "A", lot + 1));
        if (terminal) {
            sources.put("C", List.of(1, entries.size()));
            entries.add(producer("raw", List.of(slot(1, "water")), "C", 1));
        }

        // Spending one A leaves lot-1 tokens, or exactly lot tokens with ready.
        // At equality one can convert all A except the explicit A port, pay
        // the remaining slots using B/C and replenish A. Raw C bypasses A.
        var make = new GraphRecipe<>("make#0", "make", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("T", 1L));
        var word = new GraphPlan<>("T", 1, true, new PlanStep.Batch(make.id(), 1), Map.of(make.id(), make),
                Map.of("A", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(word);
        long available = ready ? lot : lot - 1;
        long credit = name.equals("held") ? 1 : 0;
        var stock = new LinkedHashMap<>(Map.of("A", available + 1 - credit));
        if (credit > 0) stock.put("B", credit);
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 4L << 20, () -> false, System::nanoTime, true);
        try (var verify = new CapturedStartupVerification<>(entries, sources, word, stock, Set.of(), b, false)) {
            while (!verify.step()) {}
            if (verify.accepted() != (ready || terminal))
                throw new AssertionError(name + " n=" + slots + " reversed=" + reverse + " paid=" + ready + " " + verify.reason());
            if (b.nodes() > 50_000) throw new AssertionError("non-sparse work " + b.nodes());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked sparse guard");
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"slots","mixed","joint","choice","terminal","held"} : args)
            for (int n : new int[]{2, 7, 32, 79})
                for (boolean reverse : new boolean[]{false, true})
                    for (boolean ready : new boolean[]{true, false}) check(mode, n, reverse, ready);
    }
}
