// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;

/** Equal tool commitments do not give two different raw-material bills a common price. */
public final class SeedBillFrontierTest {
    private static final Map<String, Long> TOOL = Map.of("tool", 1L);
    private static GraphRecipe<String> row(String id, String raw, long amount) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("tool", 1),
                new GraphRecipe.Slot<>(raw, amount)), Map.of("tool", 1L, "goal", 1L));
    }

    private static Set<String> verify(GraphPlan<String> archive, Map<String, GraphRecipe<String>> catalog) {
        var options = new ArrayList<>(archive.alternatives());
        options.add(archive);
        var seen = new HashSet<String>();
        for (var plan : options) {
            if (plan != archive && (!plan.alternatives().isEmpty() || plan.seedOptimality() != null))
                throw new AssertionError("Unrelated seed proof or nested archive");
            if (!plan.target().equals("goal") || plan.amount() != 1 || !plan.seeds().equals(TOOL) ||
                    !(plan.steps() instanceof PlanStep.Batch batch) || batch.runs() != 1)
                throw new AssertionError("Wrong delivery or seed contract");
            var recipe = catalog.get(batch.recipe());
            if (recipe == null || plan.recipes().get(batch.recipe()) != recipe || batch.recipe().equals("excluded"))
                throw new AssertionError("Foreign recipe");
            if (plan.status().executable() || plan.missing().size() != 1 || !plan.initial().equals(recipe.inputs()))
                throw new AssertionError("Wrong inventory");
            var raw = plan.missing().keySet().iterator().next();
            if (!seen.add(raw) || plan.missing().get(raw) != 1L) throw new AssertionError("Dominated bill");
            // Independent literal replay. The paid tool is owned, only the raw part is bought.
            var inventory = new HashMap<>(TOOL);
            inventory.put(raw, 1L);
            recipe.inputs().forEach((k, v) -> {
                if (inventory.merge(k, -v, Long::sum) < 0) throw new AssertionError("Missing input");
            });
            recipe.outputs().forEach((k, v) -> inventory.merge(k, v, Long::sum));
            if (inventory.get("goal") != 1L || inventory.get("tool") != 1L || inventory.get(raw) != 0L)
                throw new AssertionError("Manufacture or return failed");
        }
        return seen;
    }

    private static void run(int n, boolean reverse, boolean stop) {
        var catalog = new LinkedHashMap<String, GraphRecipe<String>>();
        var expected = new HashSet<String>();
        for (int i = 0; i < n; i++) {
            String key = "raw" + i;
            catalog.put(key, row(key, key, 1));
            expected.add(key);
        }
        catalog.put("dominated", row("dominated", "raw0", 2));
        catalog.put("excluded", row("excluded", "absent", 1));
        var order = new ArrayList<>(catalog.values());
        if (reverse) Collections.reverse(order);
        var compiler = new GraphCompiler<>(order);
        var old = catalog.get("raw0");
        var initial = new GraphPlan<>("goal", 1, true, new PlanStep.Batch(old.id(), 1),
                Map.of(old.id(), old), old.inputs(), TOOL, Map.of("raw0", 1L), PlanningStatus.refill(false), 0, 0);
        var b = new PlanningBudget(0, 2_000_000, 32L << 20, () -> false, System::nanoTime);
        try (var search = new SeedPortfolio<>(compiler, initial, TOOL, TOOL, Set.of(), Set.of("excluded"), true, b)) {
            boolean complete;
            do {
                complete = search.step();
                if (stop && !search.result().alternatives().isEmpty() && !complete) {
                    var prefix = search.result();
                    var before = verify(prefix, catalog);
                    b.cancel();
                    try { search.step(); throw new AssertionError("Cancellation ignored"); }
                    catch (CancellationException expectedStop) {
                        if (!verify(search.result(), catalog).equals(before)) throw new AssertionError("Damaged archive");
                    }
                    return;
                }
            } while (!complete);
            var seen = verify(search.result(), catalog);
            if (stop || !seen.equals(expected)) throw new AssertionError("Expected " + n + " bills, got " + seen);
            if (search.productionVerifiedResult(search.result()) || initial.netProductionVerified())
                throw new AssertionError("Transferred a sibling's production receipt to the unverified primary");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Archive leak");
        }
    }

    private static void rotation() {
        var make = new GraphRecipe<>("make", "make", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("T", 2L));
        var back = new GraphRecipe<>("back", "back", List.of(new GraphRecipe.Slot<>("T", 1)), Map.of("A", 1L));
        var compiler = new GraphCompiler<>(List.of(make, back));
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("make", 1), new PlanStep.Batch("back", 1)));
        var loan = Map.of("A", 1L);
        var initial = new GraphPlan<>("T", 1, true, steps, Map.of("make", make, "back", back), loan, loan, loan,
                PlanningStatus.refill(false), 0, 0);
        var b = new PlanningBudget(0, 100_000, 1L << 20, () -> false, System::nanoTime);
        try (var search = new SeedOptimization<>(compiler, initial, Map.of(), Map.of(), Set.of(), Set.of(), true, b)) {
            while (!search.step()) {}
            var kept = search.result();
            if (kept.alternatives().size() != 1 || !PlanRetention.sameWitness(kept, initial))
                throw new AssertionError("Missing single-loan rotation " + kept.missing() + " " + b.diagnostics());
            var other = kept.alternatives().get(0);
            if (!other.seeds().equals(Map.of("T", 1L)) || !other.seeds().equals(other.missing()) ||
                    !other.initial().equals(other.seeds()) || other.seedOptimality() != null ||
                    !other.netProductionVerified() || search.productionVerifiedResult(kept) || kept.netProductionVerified())
                throw new AssertionError("Rotation changed proof scope");
            if (!(other.steps() instanceof PlanStep.Sequence seq) ||
                    !seq.children().equals(List.of(new PlanStep.Batch("back", 1), new PlanStep.Batch("make", 1))))
                throw new AssertionError("Wrong physical sequence");
            // Literal T -> A -> 2T. One T pays delivery and the other repays the loan.
            PlanVerifier.verify(other.fundedForVerification());
            PlanVerifier.verifyRuntimeInventory(other.fundedForVerification());
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Rotation leak");
        }
    }

    public static void main(String[] args) {
        rotation();
        for (boolean reverse : new boolean[]{false, true}) {
            run(3, reverse, false);
            run(38, reverse, false);
            run(38, reverse, true);
        }
    }
}
