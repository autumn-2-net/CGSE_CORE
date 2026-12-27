// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A forward attempt can stall even though a perpetually executable growth cycle exists. */
public final class NextReachableProgressTest {
    public static void main(String[] args) {
        for (String shape : List.of("grow", "convert", "growthBill", "periodBill", "longChain", "seeds",
                "slots", "reserve", "finite", "finitePeriod", "stalled", "shared", "insufficient", "alternate"))
            exercise(shape, true, 60_000_000L);
        proposalAllowance();
    }

    static void proposalAllowance() {
        var recipe = rule("turnover", List.of(input(1, "A")), "A", "T");
        long limit = 80_000;
        for (boolean exhaust : new boolean[] {false, true}) {
            var b = new PlanningBudget(0, limit, limit, 8192, 128L << 20, () -> false, System::nanoTime, true);
            try (var trial = new CapturedReachableWitness<>(List.of(recipe), Map.of("T", List.of(0), "A", List.of(0)),
                    "T", 17, Map.of("A", 1L), Set.of(), Map.of("A", 1L), true, true, b)) {
                // A one-unit scheduling estimate cannot fund a new search.
                // Only a retained candidate can report ready at this point.
                while (!trial.promising(1)) if (trial.step()) throw new AssertionError("No assembly");
                b.charge(exhaust ? limit - b.searchWork() : limit / 8);
                try {
                    while (!trial.step()) {}
                    var result = trial.result();
                    if (exhaust || result == null || !result.feasible()) throw new AssertionError("Retained candidate");
                    PlanVerifier.verify(result);
                    PlanVerifier.verifyRuntimeInventory(result);
                } catch (PlanningBudget.Exhausted expected) {
                    if (!exhaust || expected.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw expected;
                }
            }
            if (b.reservedBytes() != 0) throw new AssertionError("Retained workspace");
        }
    }

    private static CapturedRecipe.Input<String> input(long units, String... keys) {
        return new CapturedRecipe.Input<>(1, Arrays.stream(keys).map(k ->
                new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(k, units), null, false)).toList());
    }

    private static CapturedCatalog.Entry<String> rule(String id, List<CapturedRecipe.Input<String>> inputs,
                                                       String... outputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(inputs,
                Arrays.stream(outputs).map(k -> new CapturedRecipe.Amount<>(k, 1)).toList(), false, false));
    }

    static void exercise(String shape, boolean enforce, long workLimit) {
        long n = 1_000_000_000L;
        var recipes = new ArrayList<CapturedCatalog.Entry<String>>();
        var stock = switch (shape) {
            case "finite" -> Map.of("A", 3 * n - 1, "B", 1L);
            case "finitePeriod" -> Map.of("A", 1L, "fuel", 3 * n + 1);
            case "shared", "insufficient", "alternate" -> Map.of("A", 1L, "fuel", 400L);
            default -> Map.of("A", 1L);
        };
        Map<String, Long> seeds = Map.of();
        boolean ceiling = shape.equals("grow") || shape.equals("convert") || shape.equals("insufficient");
        boolean shortage = ceiling || shape.equals("reserve") || shape.equals("stalled");
        if (shape.equals("grow") || shape.equals("convert") || shape.equals("stalled"))
            recipes.add(rule("finish", List.of(input(1, "A", "B"), input(1, "Z")), "T"));
        long target = 1;
        if (shape.equals("reserve")) {
            recipes.add(rule("turnover", List.of(input(1, "A")), "A", "T"));
            seeds = Map.of("A", 2L);
        } else if (shape.equals("stalled")) {
            // Two upstream levels make the optimistic bound inconclusive.
            // Still terminate the unproductive growth word without a proof.
            recipes.add(rule("grow", List.of(input(1, "A")), "A", "A"));
            recipes.add(rule("source", List.of(input(1, "raw")), "Z"));
            recipes.add(rule("blocked", List.of(input(1, "absent")), "raw"));
        } else if (shape.equals("shared") || shape.equals("insufficient") || shape.equals("alternate")) {
            target = 400;
            var tool = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("tool", 1), "tool", false);
            var charge = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("capacity", 1), null, false);
            recipes.add(rule("finish", List.of(new CapturedRecipe.Input<>(1, List.of(tool, charge)),
                    input(1, "wire")), "T"));
            if (shape.equals("shared")) recipes.add(rule("returnTool", List.of(input(1, "A")), "tool"));
            if (shape.equals("alternate")) recipes.add(rule("other", List.of(input(1, "wire")), "T"));
            recipes.add(rule("use", List.of(input(1, "A")), "capacity"));
            recipes.add(rule("feed", List.of(input(1, "fuel")), "wire"));
        } else if (shape.equals("grow") || shape.equals("growthBill") || shape.equals("slots")) {
            if (shape.equals("growthBill")) recipes.add(rule("finish", List.of(input(n, "A")), "T"));
            if (shape.equals("slots")) recipes.add(rule("finish", List.of(input(n, "A"), input(7, "A")), "T"));
            recipes.add(rule("grow", List.of(input(1, "A")), "A", "A"));
        } else if (shape.equals("seeds")) {
            recipes.add(rule("start", List.of(input(1, "A")), "T", "B"));
            recipes.add(rule("seed", List.of(input(1, "B")), "B", "B"));
            seeds = Map.of("B", n);
        } else if (shape.equals("finite")) {
            // The final two units cannot pay the shared third unit. Switch
            // to the next source exactly one firing before the goal.
            recipes.add(rule("finish", List.of(input(n, "dust")), "T"));
            recipes.add(rule("main", List.of(input(2, "A"), input(1, "A")), "dust"));
            recipes.add(rule("last", List.of(input(1, "B")), "dust"));
        } else if (shape.equals("finitePeriod")) {
            recipes.add(rule("finish", List.of(input(n, "dust"), input(1, "fuel")), "T"));
            recipes.add(rule("return", List.of(input(1, "B")), "A", "dust"));
            recipes.add(rule("consume", List.of(input(1, "A"), input(3, "fuel")), "B"));
        } else if (shape.equals("longChain")) {
            for (int i = 0; i < 256; i++) recipes.add(rule("link" + i,
                    List.of(input(1, i == 0 ? "A" : "k" + i)), i == 255 ? "T" : "k" + (i + 1)));
        } else {
            if (!shortage) recipes.add(rule("finish", List.of(input(n, "dust")), "T"));
            recipes.add(rule("X", List.of(input(1, "A")), "B"));
            recipes.add(rule("Y", List.of(input(1, "B")), shortage ? new String[]{"A"} : new String[]{"A", "dust"}));
        }
        var producers = new LinkedHashMap<String, List<Integer>>();
        for (int i = 0; i < recipes.size(); i++) {
            var r = recipes.get(i).recipe();
            for (var output : r.outputs()) producers.computeIfAbsent(output.what(), k -> new ArrayList<>()).add(i);
            for (var slot : r.inputs()) for (var c : slot.candidates())
                if (c.remaining() != null) producers.computeIfAbsent(c.remaining(), k -> new ArrayList<>()).add(i);
        }
        var b = new PlanningBudget(0, workLimit, workLimit, 8192, 128L << 20, () -> false, System::nanoTime, true);
        try (var trial = new CapturedReachableWitness<>(recipes, producers, "T", target, stock, Set.of(), seeds,
                false, true, b)) {
            while (!trial.step()) {}
            var plan = trial.result();
            System.out.println(shape + " plan=" + (plan != null) + " work=" + b.searchWork() +
                    " compile=" + b.compilationWork() + " peak=" + b.peakBytes() + " diag=" + b.diagnostics());
            if (plan != null) {
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
                if (!plan.feasible() || !plan.missingExact().isEmpty()) throw new AssertionError("Unfunded plan");
                plan.initialExact().forEach((key, units) -> {
                    if (units.compareTo(BigInteger.valueOf(stock.getOrDefault(key, 0L))) > 0)
                        throw new AssertionError("Invented " + key);
                });
            }
            if (enforce && (shortage == (plan != null) ||
                    shortage && !b.diagnostics().contains(ceiling ? "target_ceiling" : "stable_prefix")))
                throw new AssertionError(shape);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Workspace leaked");
    }
}
