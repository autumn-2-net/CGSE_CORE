// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;
import java.util.function.Predicate;

import static org.cgse.core.CapturedRecipe.*;
import static org.cgse.core.CapturedRecipe.InputMode.*;

/** The first input P can be manufactured. Only the two other materials in
 * combination can fund the mixed slot. P is explicitly present in the
 * proposed binding and never credited to the physical stock. */
public final class CapturedSupportSplitTest {
    private static final long MEMORY = 8L << 20;
    private static final Predicate<String> PRODUCED = "P"::equals;

    private static Candidate<String> item(String key, long unit) {
        return new Candidate<>(new Amount<>(new String(key), unit), null, false);
    }

    private static Input<String> one(String key, long unit) {
        return new Input<>(1, List.of(item(key, unit)), INDIVISIBLE);
    }

    private static CapturedRecipe<String> order(long copies, InputMode mode, boolean sibling) {
        var upstream = one("P", 1);
        var slot = new Input<>(copies, List.of(item("A", 2), item("B", 3)), mode);
        var slots = sibling ? List.of(upstream, slot, one("A", 2)) : List.of(upstream, slot);
        return new CapturedRecipe<>(slots, List.of(new Amount<>("T", 1)), false, false);
    }

    private static GraphRecipe<String> choose(CapturedRecipe<String> recipe, Map<String, Long> stock, GraphMode mode,
                                               boolean repair, Predicate<String> produced, PlanningBudget budget) {
        try (var domain = recipe.domain(budget)) {
            var hint = CapturedBindingChoice.select(recipe, domain.encoder(), stock, Set.of(), mode, budget, produced, repair);
            if (hint == null) throw new AssertionError("No support binding");
            return domain.bind(hint, "trial", "source");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked " + budget.reservedBytes());
        }
    }

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, work, 0, memory, () -> false, System::nanoTime);
    }

    private static void expect(CapturedRecipe<String> recipe, Map<String, Long> stock, GraphMode mode, boolean repair,
                               Predicate<String> produced, Map<String, Long> expected) {
        var selected = choose(recipe, stock, mode, repair, produced, budget(100_000L, MEMORY));
        if (!selected.inputs().equals(expected) || !selected.outputs().equals(Map.of("T", 1L)))
            throw new AssertionError(selected.inputs() + " vs. " + expected);
    }

    private static void mixed() {
        var stock = Map.of("A", 2L, "B", 3L);
        var recipe = order(2, MIXED, false);
        var joint = Map.of("P", 1L, "A", 2L, "B", 3L);
        var whole = Map.of("P", 1L, "A", 4L);
        expect(recipe, stock, GraphMode.FULL, true, PRODUCED, joint);
        expect(recipe, stock, GraphMode.FULL, false, PRODUCED, whole);
        expect(recipe, stock, GraphMode.ACYCLIC, true, PRODUCED, whole);
        expect(recipe, stock, GraphMode.FULL, true, key -> false, whole);
        expect(order(2, INDIVISIBLE, false), stock, GraphMode.FULL, true, PRODUCED, whole);
        // First probe remains preferred when the original stock funds every slot.
        expect(recipe, joint, GraphMode.FULL, true, key -> { throw new AssertionError("Unexpected supplier"); }, joint);
        // Greedy A+A+B would block the final A. A common capacity row is required.
        expect(order(3, MIXED, true), Map.of("A", 4L, "B", 6L), GraphMode.FULL, true, PRODUCED,
                Map.of("P", 1L, "A", 4L, "B", 6L));
    }

    private static void coupled() {
        long unit = Long.MAX_VALUE / 2 + 1;
        var wide = new Input<>(2, List.of(item("A", unit), item("B", unit)), MIXED);
        var both = new Input<>(2, List.of(item("A", 1), item("B", 1)), MIXED);
        var upstream = one("P", 1);
        var alternate = new Input<>(2, List.of(item("P", 1), item("L", 1), item("R", 1)), MIXED);
        var out = List.of(new Amount<>("T", 1));
        for (boolean reverse : List.of(false, true)) {
            // Neither candidate can represent two copies. Each single debit fits.
            var overflow = new CapturedRecipe<>(reverse ? List.of(wide, upstream)
                    : List.of(upstream, wide), out, false, false);
            expect(overflow, Map.of("A", unit, "B", unit), GraphMode.FULL, true, PRODUCED,
                    Map.of("P", 1L, "A", unit, "B", unit));
            // A alone can fund either slot, but not both at once.
            var common = new CapturedRecipe<>(reverse ? List.of(both, upstream, one("A", 1))
                    : List.of(one("A", 1), upstream, both), out, false, false);
            expect(common, Map.of("A", 2L, "B", 1L), GraphMode.FULL, true, PRODUCED,
                    Map.of("P", 1L, "A", 2L, "B", 1L));
            // The fixed P cannot also be promised to the flexible slot.
            var credit = new CapturedRecipe<>(reverse ? List.of(alternate, both, upstream)
                    : List.of(upstream, both, alternate), out, false, false);
            expect(credit, Map.of("A", 1L, "B", 1L, "L", 1L, "R", 1L), GraphMode.FULL, true, PRODUCED,
                    Map.of("P", 1L, "A", 1L, "B", 1L, "L", 1L, "R", 1L));
        }
    }

    private static void interruption() {
        var recipe = order(2, MIXED, false);
        var stock = Map.of("A", 2L, "B", 3L);
        var measured = budget(100_000, MEMORY);
        choose(recipe, stock, GraphMode.FULL, true, PRODUCED, measured);
        // A tighter account can decline an optional hint, find a cheaper
        // representation or stop. In every case the account must be released.
        long peak = measured.peakBytes();
        for (long bytes : new long[]{1, peak / 2, peak - 1, peak}) {
            var cap = budget(100_000, bytes);
            try {
                var selected = choose(recipe, stock, GraphMode.FULL, true, PRODUCED, cap);
                if (bytes == 1 || !selected.outputs().equals(Map.of("T", 1L)) ||
                        !Set.of(Map.of("P", 1L, "A", 2L, "B", 3L), Map.of("P", 1L, "A", 4L))
                                .contains(selected.inputs()))
                    throw new AssertionError("Damaged binding under memory pressure");
            } catch (PlanningBudget.Exhausted expected) {
                if (bytes == peak || expected.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw expected;
            }
            if (cap.peakBytes() > bytes) throw new AssertionError("Exceeded memory budget");
        }
        try {
            choose(recipe, stock, GraphMode.FULL, true, PRODUCED, budget(1, MEMORY));
            throw new AssertionError("Expected a work stop");
        } catch (PlanningBudget.Exhausted expected) {
            if (expected.limit() == PlanningBudget.Limit.MEMORY_LIMIT) throw expected;
        }
        int[] uses = {0};
        try {
            choose(recipe, stock, GraphMode.FULL, true, key -> {
                if (PRODUCED.test(key) && ++uses[0] == 2) throw new CancellationException();
                return PRODUCED.test(key);
            }, budget(100_000, MEMORY));
            throw new AssertionError("Cancellation not observed");
        } catch (CancellationException expected) {
            if (uses[0] != 2) throw expected;
        }
    }

    public static void main(String[] args) {
        mixed();
        coupled();
        interruption();
        System.out.println("CapturedSupportSplitTest OK");
    }
}
