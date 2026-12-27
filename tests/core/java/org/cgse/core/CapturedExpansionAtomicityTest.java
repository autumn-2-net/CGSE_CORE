// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;

public final class CapturedExpansionAtomicityTest {
    private static CapturedRecipe.Candidate<String> material(String key, long amount) {
        return new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, amount), null, false);
    }

    private static CapturedRecipe.Input<String> single(String key) {
        return new CapturedRecipe.Input<>(1, List.of(material(key, 1)), CapturedRecipe.InputMode.INDIVISIBLE);
    }

    private static CapturedRecipe<String> make(List<CapturedRecipe.Input<String>> inputs) {
        return new CapturedRecipe<>(inputs, List.of(new CapturedRecipe.Amount<>("T", 1)), false, false);
    }

    private static void balance(PlanningMemory pool, PlanningBudget budget, long expected) {
        if (pool.used() != expected || budget.reservedBytes() != expected)
            throw new AssertionError("expected=" + expected + " local=" + budget.reservedBytes() + " pool=" + pool.used());
    }

    private static void prepare() {
        var pool = new PlanningMemory(2048);
        var other = new PlanningBudget(0, 100_000, () -> false).memory(pool);
        var budget = new PlanningBudget(0, 100_000, () -> false).memory(pool);
        var recipe = make(List.of(single("A"), single("B")));
        var cursor = recipe.expand(budget);
        try {
            other.reserve(1952);
            try {
                cursor.next();
                throw new AssertionError("global contention should refuse the unbuilt variant");
            } catch (PlanningBudget.Exhausted limit) {
                if (limit.limit() != PlanningBudget.Limit.MEMORY_LIMIT || !cursor.hasNext()) throw limit;
            }
            other.release(1952);
            long afterFailure = budget.reservedBytes();
            System.out.println("prepare held=" + afterFailure + " pool=" + pool.used());
            var fresh = new PlanningBudget(0, 100_000, () -> false);
            var expected = recipe.expand(fresh).next();
            var obtained = cursor.next();
            if (!expected.equals(obtained) || cursor.hasNext() || afterFailure != 0)
                throw new AssertionError("partial preparation leaked, duplicated or skipped a variant");
            balance(pool, budget, fresh.reservedBytes());
        } finally {
            other.closeMemory();
            budget.closeMemory();
        }
    }

    private static void overflow() {
        var pool = new PlanningMemory(4096);
        var budget = new PlanningBudget(0, 100_000, () -> false).memory(pool);
        var input = new CapturedRecipe.Input<>(2, List.of(material("A", 1), material("B", Long.MAX_VALUE)),
                CapturedRecipe.InputMode.INDIVISIBLE);
        var cursor = make(List.of(input)).expand(budget);
        try {
            var first = cursor.next();
            long retained = budget.reservedBytes();
            if (first.slots().size() != 1 || !first.slots().get(0).key().equals("A")
                    || first.slots().get(0).amount() != 2 || !first.outputs().equals(Map.of("T", 1L)))
                throw new AssertionError("wrong first variant");
            for (int i = 0; i < 2; i++) {
                try {
                    cursor.next();
                    throw new AssertionError("overflow must not publish a variant");
                } catch (ArithmeticException expected) {
                    if (!cursor.hasNext()) throw new AssertionError("skipped unrepresentable variant");
                }
                balance(pool, budget, retained);
            }
        } finally {
            budget.closeMemory();
        }
    }

    private static void cancel() {
        var pool = new PlanningMemory(4096);
        var budget = new PlanningBudget(0, 100_000, () -> pool.used() > 0).memory(pool);
        var input = new CapturedRecipe.Input<>(2, List.of(material("A", 1), material("B", 1)),
                CapturedRecipe.InputMode.MIXED);
        var cursor = make(List.of(input)).expand(budget);
        try {
            cursor.next();
            throw new AssertionError("expected cancellation while preparing mixed alternatives");
        } catch (CancellationException expected) {
            if (!cursor.hasNext()) throw new AssertionError("cancellation advanced cursor");
            balance(pool, budget, 0);
        } finally {
            budget.closeMemory();
        }
    }

    public static void main(String[] args) {
        if (args.length == 0) args = new String[]{"prepare", "overflow", "cancel"};
        for (String sample : args) switch (sample) {
            case "prepare" -> prepare();
            case "overflow" -> overflow();
            case "cancel" -> cancel();
            default -> throw new IllegalArgumentException(sample);
        }
    }
}
