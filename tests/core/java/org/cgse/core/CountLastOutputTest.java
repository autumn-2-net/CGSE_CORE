// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Endpoint conservation per recipe cannot see two different lossy returns to the same pool. */
public final class CountLastOutputTest {
    private static final long MEMORY = 16L << 20;
    private static final BigInteger ZERO = BigInteger.ZERO, ONE = BigInteger.ONE;

    private static GraphRecipe<String> row(String id, String key, long amount, Map<String, Long> out) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, amount)), out);
    }

    private static List<GraphRecipe<String>> actions() {
        return List.of(row("source", "R", 1, Map.of("A", 1L)),
                row("make", "A", 1, Map.of("B", 1L, "T", 1L)),
                row("first", "B", 3, Map.of("A", 2L)),
                row("second", "B", 3, Map.of("A", 2L, "U", 1L)),
                row("cheap", "A", 2, Map.of("B", 1L)),
                new GraphRecipe<>("consume", "consume", List.of(new GraphRecipe.Slot<>("A", 1, 0),
                        new GraphRecipe.Slot<>("A", 1, 1, true, true)), Map.of("T", 1L, "A", 1L)),
                row("feed", "R", 2, Map.of("B", 1L)));
    }

    private static BigInteger[] uses(int sources) {
        return new BigInteger[]{BigInteger.valueOf(sources), BigInteger.valueOf(6), ONE, ONE, ZERO, ZERO, ZERO};
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }

    // Enumerate real pushes, including batched calls with a read arc. Do not
    // consult a count row, scheduling model or the CGSE execution simulator.
    private record State(int a, int b, int[] runs) {}

    private static void replay(CountGuard guard) {
        int[] cap = {4, 6, 1, 1, 1, 1, 2};
        int[] debitA = {0, 1, 0, 0, 2, 1, 0}, debitB = {0, 0, 3, 3, 0, 0, 0};
        int[] outA = {1, 0, 2, 2, 0, 0, 0}, outB = {0, 1, 0, 0, 1, 0, 1};
        var todo = new ArrayDeque<State>();
        todo.add(new State(0, 0, new int[cap.length]));
        var seen = new HashSet<String>();
        boolean cheap = false, feed = false, read = false;
        while (!todo.isEmpty()) {
            State s = todo.removeFirst();
            if (!seen.add(Arrays.toString(s.runs))) continue;
            if (s.runs[guard.recipe()] > 0) {
                BigInteger total = ZERO;
                for (var term : guard.required().terms().entrySet())
                    total = total.add(term.getValue().multiply(BigInteger.valueOf(s.runs[term.getKey()])));
                check(total.compareTo(guard.required().upper()) <= 0, "rejected " + Arrays.toString(s.runs));
                cheap |= s.runs[4] > 0;
                read |= s.runs[5] > 0;
                feed |= s.runs[6] > 0;
            }
            for (int i = 0; i < cap.length; i++) for (int n = 1; n <= cap[i] - s.runs[i]; n++) {
                int a = s.a - n * debitA[i], b = s.b - n * debitB[i];
                if (a < (i == 5 ? 1 : 0) || b < 0) break;
                int[] next = s.runs.clone();
                next[i] += n;
                todo.addLast(new State(a + n * outA[i], b + n * outB[i], next));
            }
        }
        check(cheap && read && feed, "untested alternatives");
    }

    private enum Mode { CHECK, CANCEL, DENY, OMIT, RESTRICT }

    private static void test(Mode mode) {
        var budget = new PlanningBudget(0, 1_000_000, MEMORY, () -> false, System::nanoTime);
        var proposed = uses(3);
        try (var model = RecipeCountModel.region(actions(), Map.of("T", BigInteger.valueOf(6), "A", ONE),
                     Map.of(), Set.of("R"), budget);
             var topology = new CountScheduleTopology<>(model, proposed, budget, true).forOrdering();
             var trial = new CountRefinedProjection<>(model, budget, 500_000, 512, true, proposed)) {
            while (!topology.step()) {}
            while (!trial.step()) {}
            check(topology.largestGroup() > 1 && trial.result() != null, "not a balanced cycle");
            if (mode == Mode.CHECK) {
                var answer = new ArrayList<CountGuard>();
                check(CountLastOutput.separate(model, topology, proposed, proposed, budget, answer::add), "no cut");
                check(answer.size() == 1, "ambiguous separation");
                replay(answer.get(0));
                // One more source really can run: make three, fire first,
                // make three again, fire second. Keep this feasible raw point.
                check(!CountLastOutput.separate(model, topology, uses(4), proposed, budget, answer::add),
                        "trimmed conflict excluded the untrimmed plan");
            }
            if (mode == Mode.RESTRICT) model.graphMode = GraphMode.ACYCLIC;
            if (mode == Mode.OMIT) trial.omit(6);
            long held = mode == Mode.DENY ? MEMORY - budget.reservedBytes() : 0;
            if (held != 0) budget.reserve(held);
            if (mode == Mode.CANCEL) budget.cancel();
            try {
                boolean again = trial.refineClosed(topology, proposed);
                check(mode != Mode.CANCEL && again == (mode == Mode.CHECK), "wrong boundary");
                if (again) {
                    check(trial.refined() && trial.result() == null, "point left published");
                    while (!trial.step()) {}
                } else check(Arrays.equals(trial.result(), proposed), "lost original proposal");
            } catch (CancellationException cancelled) {
                if (mode != Mode.CANCEL) throw cancelled;
            } finally {
                if (held != 0) budget.release(held);
            }
        }
        check(budget.reservedBytes() == 0, "leaked separation or branch accounting");
    }

    public static void main(String[] args) {
        for (Mode mode : Mode.values()) test(mode);
    }
}
