// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

public final class CapturedSparseSlotsTest {
    public static void main(String[] args) {
        // First-choice greedy fails. All 127 earlier assignments must move.
        chain(128, 8192, 8L << 20, true);
        chain(128, 100_000, 512L << 10, true);
        chain(129, 100_000, 8L << 20, true);
        chain(129, 100_000, 256L << 10, false);
        variableSupply(1);
        variableSupply(3);
        tooManyEdges();
        System.out.println("CapturedSparseSlotsTest passed");
    }

    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, 1_000_000, 8192, bytes, () -> false, System::nanoTime)
                .unitCompatibility((a, b) -> true);
    }

    private static Input<Integer> input(int size, int... keys) {
        var options = new ArrayList<Candidate<Integer>>();
        for (int key : keys) options.add(new Candidate<>(new Amount<>(key, size), null, false));
        return new Input<>(1, options, InputMode.INDIVISIBLE);
    }

    private static void chain(int n, long work, long bytes, boolean funded) {
        var budget = budget(work, bytes);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var inputs = new ArrayList<Input<Integer>>();
        for (int i = 1; i < n; i++) inputs.add(input(1, i, i + 1));
        inputs.add(input(1, 1, 0, 1));
        try (var slots = new CapturedSlotMatching<Integer>(Map.of(), k -> k == 0 ? ZERO : ONE, rows, budget)) {
            for (int i = 0; i < n; i++) check(slots.add(0, inputs.get(i), k -> {}) == i, "add slot");
            prepare(slots);
            point(slots, ONE);
            check(slots.declined() != funded && !slots.retry() && rows.size() == 1, "funding or spurious cut");
            if (funded) for (int i = 0; i < n; i++) take(slots, i, inputs.get(i), i == n - 1 ? 0 : 1);
        }
        check(budget.reservedBytes() == 0, "chain leak");
        budget.closeMemory();
    }

    private static void variableSupply(int q) {
        var budget = budget(100_000, 8L << 20);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // Most keys cannot help the last two slots. A fixed debit from 1
        // is part of the resource expression even when several units remain.
        var resources = Map.of(501, Map.of(1, ONE.negate()), 1, Map.of(0, valueOf(q)));
        try (var slots = new CapturedSlotMatching<Integer>(resources, k -> switch (k) {
            case 0 -> ZERO;
            case 1 -> valueOf(3L * q);
            case 501 -> valueOf(q - 1);
            default -> valueOf(q);
        }, rows, budget)) {
            for (int i = 1; i <= 129; i++)
                check(slots.add(0, input(q, 0, i), k -> {}, q, 1) == i - 1, "pad");
            var first = input(q, 0, 500);
            var second = input(q, 500, 0, 501, 500);
            slots.add(0, first, k -> {}, q, 1);
            slots.add(0, second, k -> {}, q, 1);
            prepare(slots);
            int before = rows.size();
            point(slots, ONE, ZERO, ZERO);
            check(!slots.declined() && slots.retry() && rows.size() == before + 1, "deficit");
            var cut = rows.get(before);
            check(cut.terms().equals(Map.of(0, TWO, q == 1 ? 1 : 2, ONE.negate())) &&
                    cut.upper().equals(ONE), "lost zero-capacity producer");
            point(slots, ONE, ONE, ONE);
            check(!slots.declined() && !slots.retry(), "newly funded");
            for (int i = 1; i <= 129; i++) take(slots, i - 1, input(q, 0, i), 1);
            take(slots, 129, first, 1);
            take(slots, 130, second, 2);
            point(slots, ZERO, ZERO, ZERO);
            check(!slots.declined() && !slots.retry(), "empty demand after retry");
        }
        check(budget.reservedBytes() == 0, "variable supply leak");
        budget.closeMemory();
    }

    private static void tooManyEdges() {
        var budget = budget(100_000, 8L << 20);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        try (var slots = new CapturedSlotMatching<Integer>(Map.of(), k -> ONE, rows, budget)) {
            // 129 distinct sets of 128 active choices exceed both limits.
            for (int i = 1; i <= 129; i++) {
                var keys = new int[128];
                for (int j = 0; j < 128; j++) keys[j] = (i + j) % 129;
                check(slots.add(0, input(1, keys), k -> {}) == i - 1, "add wide slot");
            }
            prepare(slots);
            point(slots, ONE);
            check(slots.declined() && !slots.retry() && rows.size() == 1, "real edge limit");
        }
        check(budget.reservedBytes() == 0, "edge limit leak");
        budget.closeMemory();
    }

    private static void prepare(CapturedSlotMatching<Integer> slots) {
        check(slots.prepare(false), "prepare");
        while (!slots.prepareStep(() -> 2)) {}
    }

    private static void point(CapturedSlotMatching<Integer> slots, BigInteger... counts) {
        slots.begin(counts);
        while (!slots.step()) {}
    }

    private static void take(CapturedSlotMatching<Integer> slots, int id, Input<Integer> input, int index) {
        var picks = new LinkedHashMap<Integer, BigInteger>();
        check(slots.take(id, input, ONE, picks) && picks.equals(Map.of(index, ONE)), "restoring " + id);
    }

    private static void check(boolean success, String why) {
        if (!success) throw new AssertionError(why);
    }
}
