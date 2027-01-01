// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;
import static org.cgse.core.CountPeriodPipelineTest.recipe;

/** Zero-use alternatives cannot change per-push semantics or spend the selected word's workspace. */
public final class CountScheduleSupportTest {
    private static final Map<String, BigInteger> ACTIVE = Map.of("A", valueOf(15), "B", valueOf(30), "C", valueOf(15));

    private static List<GraphRecipe<String>> recipes(int extras, long seed) {
        var rules = new ArrayList<>(List.of(
                recipe("A", Map.of("R", 1L), Map.of("X", 1L, "Y", 2L)),
                recipe("B", Map.of("X", 2L, "Y", 1L), Map.of("Z", 1L)),
                recipe("C", Map.of("Z", 2L), Map.of("X", 3L, "T", 1L))));
        for (int i = 0; i < extras; i++) rules.add(new GraphRecipe<>("other" + i, "other" + i,
                List.of(new GraphRecipe.Slot<>("alt" + i, 1, 0, i == 0)), Map.of("T", 1L)));
        Collections.shuffle(rules, new Random(seed));
        return rules;
    }

    private static BigInteger[] counts(List<GraphRecipe<String>> rules) {
        return rules.stream().map(r -> ACTIVE.getOrDefault(r.id(), ZERO)).toArray(BigInteger[]::new);
    }

    private static void paired(int extras, long seed, boolean funded, boolean flow) {
        // With one X the valid word is (A,B,C,B)^15. With zero X the only
        // possible last action is B. Its predecessor marking (X2,Y1,Z0)
        // cannot be the output of A (Y2), B (Z1) or C (X3).
        var b = new PlanningBudget(0, 16_384, 1L << 20, () -> false, System::nanoTime);
        var rules = recipes(extras, seed);
        var stock = funded ? Map.of("R", 15L, "Z", 1L, "X", 1L) : Map.of("R", 15L, "Z", 1L);
        var counts = counts(rules);
        try (var m = CountScheduleInput.fixed(rules, Map.of("T", valueOf(15)), stock, Set.of(), b);
             var s = flow ? CountSchedule.forFlow(m, counts, b, false) : new CountSchedule<>(m, counts, b)) {
            while (!s.step()) b.charge(1);
            if (!Arrays.equals(counts, s.counts())) throw new AssertionError("Lost global coordinates");
            if (funded) {
                if (s.result() != CountSchedule.Result.WITNESS) throw new AssertionError("Lost word");
                CountPeriodBoundaryTest.replay(s.witness(), rules, stock, ACTIVE);
            } else if (s.result() != CountSchedule.Result.DEAD) throw new AssertionError("Lost fixed-vector contradiction");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Workspace leak");
    }

    private static void ownership() {
        var b = new PlanningBudget(0, 100_000, () -> false);
        var stock = Map.of("R", 15L, "Z", 1L, "X", 1L, "alt0", 1L);
        try (var m = RecipeCountModel.forShell(recipes(40, 918883), Map.of("T", valueOf(15)), stock, Set.of(), b);
             var pool = new CountScheduleContinuations<>(m, b)) {
            var counts = counts(m.recipes);
            int inactive = 0;
            while (!m.recipes.get(inactive).id().equals("other0")) inactive++;
            var old = counts.clone();
            var paused = pool.acquire(counts);
            try (paused) {
                if (paused.step() || !pool.retain(paused)) throw new AssertionError("Dormant configuration blocked lease");
                counts[inactive] = ONE;
                if (paused.sameCounts(counts) || !paused.sameCounts(old)) throw new AssertionError("Identity aliased");
                if (pool.acquire(old) != paused || pool.hasPending()) throw new AssertionError("Lost exclusive lease");
                while (!paused.step()) {}
                CountPeriodBoundaryTest.replay(paused.witness(), m.recipes, stock, ACTIVE);
                pool.remember(old, paused.witness());
                if (pool.witness(old) != paused.witness() || pool.witness(counts) != null)
                    throw new AssertionError("Memo escaped original vector");
            }
            try (var active = pool.acquire(counts)) {
                if (pool.retain(active)) throw new AssertionError("Active per-push debit ignored");
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Ownership leak");
    }

    private static void interruption() {
        var rules = recipes(133, 7781);
        var counts = counts(rules);
        for (int stop = 0; stop < 48; stop++) {
            var left = new AtomicInteger(Integer.MAX_VALUE);
            var b = new PlanningBudget(0, 16_384, () -> left.getAndDecrement() == 0);
            try (var m = CountScheduleInput.fixed(rules, Map.of("T", valueOf(15)),
                    Map.of("R", 15L, "Z", 1L, "X", 1L), Set.of(), b)) {
                long before = b.reservedBytes();
                left.set(stop);
                try (var s = CountSchedule.forFlow(m, counts, b, false)) {
                    while (!s.step()) {}
                    if (left.get() < 0) throw new AssertionError("Ignored interruption");
                } catch (CancellationException expected) {}
                if (b.reservedBytes() != before) throw new AssertionError("Interruption leak " + stop);
            }
        }
    }

    public static void main(String[] args) {
        for (int extras : new int[]{1, 1511}) for (long seed = 9; seed <= 11; seed++)
            for (boolean funded : List.of(false, true)) for (boolean flow : List.of(false, true))
                paired(extras, seed, funded, flow);
        ownership();
        interruption();
        System.out.println("Selected counts, original coordinates, replay, lease, per-push semantics and cancellation passed");
    }
}
