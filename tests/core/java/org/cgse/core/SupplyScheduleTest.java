// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;

/** Individual capacity estimates can overstate joint supply. Debit every
 * physical batch in the returned word, including the shared stock. */
public final class SupplyScheduleTest {
    private static final String T = "target";

    private static void replay(PlanStep step, Map<String, GraphRecipe<String>> source,
                               Map<String, Long> live) {
        if (step instanceof PlanStep.Sequence sequence) {
            for (var child : sequence.children()) replay(child, source, live);
        } else if (step instanceof PlanStep.Repeat repeat) {
            for (long i = 0; i < repeat.times(); i++) replay(repeat.body(), source, live);
        } else if (step instanceof PlanStep.Batch batch) {
            var recipe = Objects.requireNonNull(source.get(batch.recipe()));
            recipe.inputs().forEach((k, n) -> {
                long remain = live.merge(k, -Math.multiplyExact(n, batch.runs()), Math::addExact);
                if (remain < 0) throw new AssertionError("spent twice " + k);
            });
            recipe.outputs().forEach((k, n) ->
                    live.merge(k, Math.multiplyExact(n, batch.runs()), Math::addExact));
        }
    }

    private static void run(int n, boolean reverse, boolean feedback, boolean shortByOne) {
        var inventory = new LinkedHashMap<String, Long>();
        var rows = new ArrayList<GraphRecipe<String>>();
        long target = 0, ore = 0;
        for (int i = 0; i < n; i++) {
            String id = "feed" + i;
            long copies = 1 + i % 4, size = 1 + i % 3;
            rows.add(new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(id, 1),
                    new GraphRecipe.Slot<>("ore", size)), Map.of("M", size, "D", size)));
            target += size * copies;
            ore += size * copies;
            inventory.put(id, copies);
        }
        inventory.put("ore", ore - (shortByOne ? 1 : 0));
        inventory.put(T, target + 1); // cannot satisfy a fresh-production order
        if (feedback) rows.add(new GraphRecipe<>("loop", "loop", List.of(
                new GraphRecipe.Slot<>("M", 3), new GraphRecipe.Slot<>("D", 1)), Map.of("D", 2L)));
        rows.add(new GraphRecipe<>("end", "end", List.of(
                new GraphRecipe.Slot<>("M", 1), new GraphRecipe.Slot<>("D", 1)), Map.of(T, 1L)));
        if (reverse) Collections.reverse(rows);
        var source = new LinkedHashMap<String, GraphRecipe<String>>();
        for (var row : rows) source.put(row.id(), row);
        // Each T needs one M. Only raw ore yields M, one for one.
        var budget = new PlanningBudget(0, shortByOne ? 65536 : 8192, 8L << 20, () -> false, System::nanoTime);
        try {
            var solver = new GraphPlanner<>(new GraphCompiler<>(rows));
            var plan = solver.plan(T, target, inventory, false, true, budget);
            if (shortByOne) {
                if (plan.feasible()) throw new AssertionError("overcommitted the shared input");
            } else if (!plan.feasible()) throw new AssertionError("lost supply " + budget.diagnostics());
            if (plan.feasible() || !plan.missingExact().isEmpty()) {
                PlanVerifier.verify(plan.feasible() ? plan : plan.fundedForVerification());
                var paid = new LinkedHashMap<>(inventory);
                plan.missingExact().forEach((k, x) -> paid.merge(k, x.longValueExact(), Math::addExact));
                long start = paid.get(T);
                replay(plan.steps(), source, paid);
                if (paid.get(T) - start < target) throw new AssertionError("used opening target");
            }
        } catch (PlanningBudget.Exhausted limit) {
            if (!shortByOne || limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw limit;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("ledger leak " + budget.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (int n : new int[]{7, 23, 48})
            for (boolean rev : List.of(false, true))
                for (boolean feedback : List.of(false, true))
                    for (boolean missing : List.of(false, true)) run(n, rev, feedback, missing);
    }
}
