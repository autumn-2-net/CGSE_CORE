// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Repeated equal macro firings must not duplicate their full serialized bodies. */
public final class LinearMacroSharingTest {
    private static final int LENGTH = 223, REPEATS = 113;

    public static void main(String[] args) {
        var rules = new LinkedHashMap<String, GraphRecipe<String>>();
        for (String branch : List.of("A", "B")) {
            for (int i = 0; i < LENGTH; i++) {
                String key = branch + i;
                String out = i + 1 == LENGTH ? "goal" : branch + (i + 1);
                // The second stage fires twice, then the third absorbs both units.
                rules.put(key, new GraphRecipe<>(key, key, List.of(new GraphRecipe.Slot<>(key, i == 2 ? 2 : 1)),
                        Map.of(out, i == 0 ? 2L : 1L)));
            }
        }
        var budget = new PlanningBudget(0, 67_108_864, 128L << 20, () -> false, System::nanoTime);
        try (var compiled = new LinearMacroCompilation<>(rules, "goal", Set.of(), budget)) {
            while (!compiled.step()) {}
            var names = new HashMap<String, String>();
            for (var item : compiled.recipes().values()) {
                if (!rules.containsKey(item.id())) names.put(item.inputs().keySet().iterator().next(), item.id());
            }
            if (!names.keySet().equals(Set.of("A0", "B0"))) throw new AssertionError("Missing linear chain");
            // Distinct but equal ordinary leaves must not force a new program.
            var plain = new PlanStep.Sequence(List.of(new PlanStep.Batch("A0", 1), new PlanStep.Batch("A0", 1)));
            if (compiled.expand(plain) != plain) throw new AssertionError("Rewrote an unchanged sequence");

            var word = new ArrayList<PlanStep>();
            for (int i = 0; i < REPEATS; i++) for (long runs : new long[] { 1, 2 }) {
                word.add(new PlanStep.Batch(names.get("A0"), runs));
                word.add(new PlanStep.Batch(names.get("B0"), runs));
            }
            var root = compiled.expand(new PlanStep.Sequence(word));
            var initial = Map.of("A0", 3L * REPEATS, "B0", 3L * REPEATS);
            var plan = new GraphPlan<>("goal", 6L * REPEATS, false, root, rules, initial, Map.of(), Map.of(),
                    GraphPlan.Result.FEASIBLE, 0, 0);
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
            var cursor = new PlanCursor(root);
            for (int turn = 0; turn < 4 * REPEATS; turn++) {
                String branch = turn % 2 == 0 ? "A" : "B";
                long runs = 1 + turn / 2 % 2;
                for (int i = 0; i < LENGTH; i++) {
                    var batch = cursor.current();
                    long expected = i == 1 ? 2 * runs : runs;
                    if (batch == null || !batch.recipe().equals(branch + i) || batch.runs() != expected)
                        throw new AssertionError("Changed execution at turn " + turn + " stage " + i);
                    if (turn == 6 && i == 1) cursor = new PlanCursor(root, cursor.snapshot());
                    cursor.dispatched(expected);
                }
            }
            if (cursor.current() != null) throw new AssertionError("Extra operations");
            CountSharedPassTest.checkProgramSize(root);
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked rewrite memory");
    }
}
