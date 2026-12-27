// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A revisited pass may be both a prefix and a child of the accelerated period. */
public final class CountSharedPassTest {
    private static final int PHASES = 225, CHAIN = 223, TURNS = 4;
    private static final int HOST_PROGRAM_LIMIT = 100_000;

    private static GraphRecipe<String> rule(String name, Map<String, Long> outputs, String... keys) {
        var slots = new ArrayList<GraphRecipe.Slot<String>>();
        for (var key : keys) slots.add(new GraphRecipe.Slot<>(key, 1, slots.size()));
        return new GraphRecipe<>(name, name, slots, outputs);
    }

    public static void main(String[] args) {
        // Each phase passes X through the same chain. Only the final phase earns a goal.
        // Thus a full turn has 50,400 operations. Duplicating the first turn's edges
        // in the prefix and the repeated body exceeds the host's reference ceiling.
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var counts = new BigInteger[PHASES + CHAIN];
        for (int i = 0; i < PHASES; i++) {
            var out = new LinkedHashMap<String, Long>();
            out.put("C" + ((i + 1) % PHASES), 1L);
            out.put("X1", 1L);
            if (i + 1 == PHASES) out.put("goal", 1L);
            String name = "a" + i;
            recipes.put(name, rule(name, out, "C" + i, "X0"));
            counts[i] = BigInteger.valueOf(TURNS);
        }
        for (int i = 1; i <= CHAIN; i++) {
            String name = "d" + i;
            recipes.put(name, rule(name, Map.of("X" + ((i + 1) % (CHAIN + 1)), 1L), "X" + i));
            counts[PHASES + i - 1] = BigInteger.valueOf(PHASES * TURNS);
        }

        var stock = Map.of("C0", 1L, "X0", 1L);
        var budget = new PlanningBudget(0, 67_108_864, 128L << 20, () -> false, System::nanoTime);
        PlanStep root;
        try (var model = CountScheduleInput.fixed(List.copyOf(recipes.values()),
                Map.of("goal", BigInteger.valueOf(TURNS)), stock, Set.of(), budget);
             var schedule = new CountSchedule<>(model, counts, budget)) {
            while (!schedule.step()) {}
            root = schedule.witness();
            if (root == null) throw new AssertionError("No serial witness " + schedule.result());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked schedule memory");
        replay(root, recipes, stock);
        checkProgramSize(root);
    }

    // The codec stores a row per identity but writes every outgoing reference of each row.
    private static void checkProgramSize(PlanStep root) {
        var seen = Collections.newSetFromMap(new IdentityHashMap<PlanStep, Boolean>());
        var todo = new ArrayDeque<PlanStep>();
        todo.push(root);
        long edges = 0;
        while (!todo.isEmpty()) {
            var step = todo.pop();
            if (!seen.add(step)) continue;
            if (step instanceof PlanStep.Sequence s) {
                edges += s.children().size();
                todo.addAll(s.children());
            } else if (step instanceof PlanStep.Repeat r) {
                edges++;
                todo.push(r.body());
            }
        }
        if (edges > HOST_PROGRAM_LIMIT || seen.size() > HOST_PROGRAM_LIMIT)
            throw new AssertionError("Unsavable schedule, rows=" + seen.size() + ", references=" + edges);
    }

    private static void replay(PlanStep root, Map<String, GraphRecipe<String>> recipes, Map<String, Long> initial) {
        var held = new HashMap<>(initial);
        var cursor = new PlanCursor(root);
        for (int i = 0; i < TURNS * PHASES * (CHAIN + 1); i++) {
            // Save inside the second turn, with an active shared leaf and a partially paid period.
            var batch = cursor.current();
            if (i == PHASES * (CHAIN + 1) + CHAIN / 2) {
                cursor = new PlanCursor(root, cursor.snapshot());
                if (!Objects.equals(cursor.current(), batch)) throw new AssertionError("Changed cursor on reload");
            }
            if (batch == null || batch.runs() != 1) throw new AssertionError("Invalid token batch at " + i);
            var action = recipes.get(batch.recipe());
            for (var slot : action.slots()) {
                if (!held.remove(slot.key(), slot.amount())) throw new AssertionError("Unfunded input at " + i);
            }
            action.outputs().forEach((id, n) -> held.merge(id, n, Math::addExact));
            cursor.dispatched(1);
        }
        if (cursor.current() != null || !held.equals(Map.of("C0", 1L, "X0", 1L, "goal", (long) TURNS)))
            throw new AssertionError("Incorrect final inventory " + held);
    }
}
