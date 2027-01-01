// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Recheck integer lifting against original lots, including an order rejection. */
public final class CountStockRepairTest {
    private static GraphRecipe<String> rule(String id, Map<String, Long> input, Map<String, Long> output) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        input.forEach((k, n) -> slots.add(new GraphRecipe.Slot<>(k, n)));
        return new GraphRecipe<>(id, id, slots, output);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 200_000, 200_000, 8192, 16L << 20, () -> false, System::nanoTime);
    }

    public static void main(String[] args) {
        for (var lot : List.of(ONE, ONE.shiftLeft(330))) {
            redirect(lot, true);
            redirect(lot, false);
        }
        pipeline();
    }

    // The first source covers one lot, then runs out of R. Recover that
    // lot, requeue the product and redirect the balance to S. The jig is
    // both debited and returned on the second source.
    private static void redirect(BigInteger lot, boolean funded) {
        var recipes = List.of(
                rule("first", Map.of("R", 1L), Map.of("X", 1L)),
                rule("second", Map.of("S", 1L, "jig", 1L), Map.of("X", 1L, "jig", 1L)),
                rule("ship", Map.of("X", 1L), Map.of("T", 1L)));
        var rows = new LinkedHashMap<String, BalancedFlow.Material<String>>();
        for (String key : List.of("T", "X", "R", "S", "jig")) {
            var row = new BalancedFlow.Material<>(key);
            row.index = rows.size();
            row.raw = key.equals("R") || key.equals("S");
            rows.put(key, row);
        }
        for (int j = 0; j < recipes.size(); j++) {
            int col = j;
            recipes.get(j).inputs().forEach((k, n) -> rows.get(k).term(col, valueOf(n).negate()));
            recipes.get(j).outputs().forEach((k, n) -> rows.get(k).term(col, valueOf(n)));
        }
        var ship = lot.multiply(valueOf(5));
        var point = new BigInteger[]{lot, lot, ship};
        int[] wide = {0};
        var repair = new CountStockRepair<>(rows, rows.size(), point, recipes::get, j -> j == 0, bits -> wide[0]++);
        repair.seed(rows.get("T"), ZERO);
        repair.seed(rows.get("X"), lot.add(lot).subtract(ship));
        repair.seed(rows.get("R"), ZERO);
        repair.seed(rows.get("S"), funded ? ship.subtract(lot).subtract(lot) : ZERO);
        repair.seed(rows.get("jig"), ONE);
        for (int i = 0; i < 128 && !repair.done; i++) repair.step();
        if (!repair.done || repair.repaired != funded || lot.bitLength() > 128 && wide[0] == 0)
            throw new AssertionError(Arrays.toString(point));
        if (funded && (!point[0].equals(lot) || !point[1].equals(ship.subtract(lot)) || !point[2].equals(ship)))
            throw new AssertionError(Arrays.toString(point));
    }

    private static void pipeline() {
        var rules = new ArrayList<GraphRecipe<String>>();
        var needs = new LinkedHashMap<String, Long>();
        var stock = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 8; i++) {
            String x = "x" + i, left = "l" + i, right = "r" + i;
            needs.put(x, 3L);
            stock.put(left, 40L);
            stock.put(right, 80L);
            rules.add(rule(left, Map.of(left, 1L), Map.of(x, 5L, "w" + i, 3L)));
            rules.add(rule(right, Map.of(right, 2L), Map.of(x, 2L, "w" + i, 1L)));
        }
        rules.add(rule("ship", needs, Map.of("T", 1L)));
        var compiler = new GraphCompiler<>(rules);
        var b = budget();
        try (var flow = new BalancedFlow<>(compiler, null, null, "T", 7, stock, Set.of(), true, b)) {
            // Rejection must leave the count search alive. Both the
            // first point and its replacement must fund every output lot.
            for (int attempt = 0; attempt < 2; attempt++) {
                if (attempt > 0 && !flow.rescale()) throw new AssertionError("lost count search");
                while (!flow.step()) {}
                if (!flow.success() || !flow.gaps().isEmpty()) throw new AssertionError(b.diagnostics());
                var word = new ArrayList<PlanStep>();
                var bindings = new LinkedHashMap<String, GraphRecipe<String>>();
                for (var recipe : rules) {
                    var count = flow.counts().getOrDefault(recipe.id(), ZERO);
                    if (count.signum() == 0) continue;
                    bindings.put(recipe.id(), recipe);
                    word.add(PlanStep.batch(recipe.id(), count));
                }
                var witness = new GraphPlan<>("T", 7, false, new PlanStep.Sequence(word), bindings,
                        stock, Map.of(), Map.of(), PlanningStatus.funded(), 0, 0);
                PlanVerifier.verify(witness);
                PlanVerifier.verifyRuntimeInventory(witness);
                if (!witness.patternTimesExact().equals(flow.counts())) throw new AssertionError(flow.counts());
            }
            // Continued rejection must drain, not regenerate the same lot forever.
            while (flow.rescale()) {
                while (!flow.step()) {}
                if (!flow.success()) break;
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("retry leak");
        try (var trial = new BalanceTrial<>(compiler, "T", 7, stock, Set.of(), false, true, b, System.nanoTime())) {
            while (!trial.step()) {}
            var plan = trial.result();
            if (plan == null || !plan.status().executable() || !plan.missingExact().isEmpty())
                throw new AssertionError(b.diagnostics());
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", plan.amount(), plan.seeds()).forEach((k, n) -> {
                if (n.compareTo(valueOf(stock.getOrDefault(k, 0L))) > 0) throw new AssertionError(k);
            });
        }
        if (b.reservedBytes() != 0) throw new AssertionError("assembly leak");
    }
}
