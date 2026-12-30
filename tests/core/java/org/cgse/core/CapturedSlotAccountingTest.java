// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CapturedRecipe.*;

/** Independent assignment oracle for terminal bills and exact supply cuts. */
public final class CapturedSlotAccountingTest {
    private static final int KEYS = 3;
    private static int funded, billed, separated, checks;

    public static void main(String[] args) {
        interruption(false);
        interruption(true);
        for (boolean reverse : new boolean[]{false, true}) {
            repeatedSeparation(2, 9, reverse);
            repeatedSeparation(33, 4, reverse);
        }
        for (int a = 1; a < 8; a++) for (int b = 1; b < 8; b++) for (int c = 1; c < 8; c++) {
            var slots = List.of(input(a), input(b), input(c));
            exercise(slots, new int[]{1, 1, 1});
            if ((a + b + c) % 3 == 0) exercise(slots, new int[]{0, 2, 1});
        }
        System.out.println("Slot assignments funded=" + funded + " billed=" + billed +
                " separated=" + separated + " other-points=" + checks);
    }

    private static Input<Integer> input(int mask) {
        var options = new ArrayList<Candidate<Integer>>();
        for (int i = 0; i < KEYS; i++) if ((mask & 1 << i) != 0)
            options.add(new Candidate<>(new Amount<>(i, 1), null, false));
        return new Input<>(1, options, InputMode.INDIVISIBLE);
    }

    private static int[] stock(int code) {
        return new int[]{code % 3, code / 3 % 3, code / 9};
    }

    private static int minimum(List<Input<Integer>> slots, int[] demand, int[] left, int i) {
        if (i == demand.length) return 0;
        if (demand[i] == 0) return minimum(slots, demand, left, i + 1);
        demand[i]--;
        int cost = 1 + minimum(slots, demand, left, i);
        for (var choice : slots.get(i).candidates()) {
            int key = choice.stack().what();
            if (left[key] == 0) continue;
            left[key]--;
            cost = Math.min(cost, minimum(slots, demand, left, i));
            left[key]++;
        }
        demand[i]++;
        return cost;
    }

    private static void exercise(List<Input<Integer>> slots, int[] demand) {
        int[] price = new int[27];
        for (int i = 0; i < price.length; i++) price[i] = minimum(slots, demand, stock(i), 0);
        for (int i = 0; i < price.length; i++) {
            priced(slots, demand, stock(i), price[i]);
            stockOnly(slots, demand, i, price);
        }
    }

    private static BigInteger[] point(int[] demand, int[] stock) {
        return new BigInteger[]{valueOf(demand[0]), valueOf(demand[1]), valueOf(demand[2]),
                valueOf(stock[0]), valueOf(stock[1]), valueOf(stock[2])};
    }

    private static boolean feasible(List<ExactLinearProgram.Constraint> rows, BigInteger[] values) {
        for (var row : rows) {
            BigInteger total = ZERO;
            for (var term : row.terms().entrySet())
                total = total.add(values[term.getKey()].multiply(term.getValue()));
            if (total.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void priced(List<Input<Integer>> slots, int[] demand, int[] stock, int minimum) {
        var budget = new PlanningBudget(0, 100_000, 2L << 20, () -> false, () -> 0)
                .unitCompatibility((a, b) -> true);
        var left = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < KEYS; i++) left.put(i, valueOf(stock[i]));
        try (var work = new CapturedStackMatching<>(left, budget)) {
            var picks = new ArrayList<Map<Integer, BigInteger>>();
            for (int i = 0; i < slots.size(); i++) {
                picks.add(new LinkedHashMap<>());
                if (demand[i] > 0) check(work.add(slots.get(i).candidates().stream()
                        .map(c -> c.stack().what()).toList(), ONE, valueOf(demand[i]), picks.get(i)), "Refused matching");
            }
            while (!work.step()) {}
            check(work.declined() == null, "Declined priced assignment");
            int[] used = new int[KEYS];
            for (int i = 0; i < slots.size(); i++) {
                int bound = 0;
                for (var pick : picks.get(i).entrySet()) {
                    int count = pick.getValue().intValueExact();
                    check(count > 0 && slots.get(i).candidates().stream()
                            .anyMatch(c -> c.stack().what().equals(pick.getKey())), "Invalid selection");
                    used[pick.getKey()] += count;
                    bound += count;
                }
                check(bound == demand[i], "Wrong selection count");
            }
            int paid = 0;
            for (int i = 0; i < KEYS; i++) {
                check(left.get(i).equals(valueOf(stock[i] - used[i])), "Wrong invoice per key");
                paid += left.get(i).min(ZERO).negate().intValueExact();
            }
            check(paid == minimum, "Did not maximize use of stock");
            if (paid == 0) funded++;
            else billed++;
        } finally {
            check(budget.reservedBytes() == 0, "Leaked priced matching");
            budget.closeMemory();
        }
    }

    private static void stockOnly(List<Input<Integer>> slots, int[] demand, int sample, int[] price) {
        var budget = new PlanningBudget(0, 100_000, 2L << 20, () -> false, () -> 0)
                .unitCompatibility((a, b) -> true);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var stock = stock(sample);
        var producers = new LinkedHashMap<Integer, Map<Integer, BigInteger>>();
        for (int i = 0; i < KEYS; i++) producers.put(i, Map.of(3 + i, ONE.negate()));
        try (var work = new CapturedSlotMatching<>(producers, i -> ZERO, rows, budget)) {
            int[] ids = new int[slots.size()];
            for (int i = 0; i < ids.length; i++) ids[i] = work.add(i, slots.get(i), key -> {});
            check(work.prepare(), "Preparation");
            while (!work.prepareStep(() -> { throw new AssertionError("Unexpected quotient"); })) {}
            var point = point(demand, stock);
            if (!feasible(rows, point)) {
                check(price[sample] > 0, "Original row rejected funded assignment");
                return;
            }
            work.begin(point);
            while (!work.step()) {}
            check(!work.declined(), "Declined tiny matching");
            if (work.retry()) {
                check(price[sample] > 0 && !feasible(rows, point), "Invalid deficit cut");
                for (int i = 0; i < price.length; i++) if (price[i] == 0) {
                    check(feasible(rows, point(demand, stock(i))), "Removed another funded stock vector");
                    checks++;
                }
                separated++;
                return;
            }
            int[] used = new int[KEYS];
            for (int i = 0; i < slots.size(); i++) if (demand[i] > 0) {
                var picks = new LinkedHashMap<Integer, BigInteger>();
                check(work.take(ids[i], slots.get(i), valueOf(demand[i]), picks), "Missing choice");
                int bound = 0;
                for (var pick : picks.entrySet()) {
                    int count = pick.getValue().intValueExact();
                    check(count > 0, "Nonpositive selection");
                    int key = slots.get(i).candidates().get(pick.getKey()).stack().what();
                    used[key] += count;
                    bound += count;
                }
                check(bound == demand[i], "Wrong selection count");
            }
            for (int i = 0; i < KEYS; i++) check(used[i] <= stock[i], "Overspent original stock");
            check(price[sample] == 0, "Missed invoice");
            funded++;
        } finally {
            check(budget.reservedBytes() == 0, "Leaked matching");
            budget.closeMemory();
        }
    }

    private static void interruption(boolean cancel) {
        var budget = new PlanningBudget(0, 100_000, 2L << 20, () -> false, () -> 0)
                .unitCompatibility((a, b) -> true);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        try (var work = new CapturedSlotMatching<Integer>(Map.of(), key -> ONE, rows, budget)) {
            work.add(0, input(3), key -> {});
            work.add(0, input(6), key -> {});
            check(work.prepare(), "Interruption setup");
            while (!work.prepareStep(() -> -1)) {}
            work.begin(new BigInteger[]{ONE});
            if (cancel) {
                check(!work.step(), "No live matching");
                budget.cancel();
                try {
                    while (!work.step()) {}
                    throw new AssertionError("Ignored cancellation");
                } catch (java.util.concurrent.CancellationException expected) {
                    check(rows.size() == 1 && !work.retry(), "Cancelled work produced a cut");
                }
            } else {
                long held = budget.availableBytes();
                budget.reserve(held);
                try {
                    while (!work.step()) {}
                    check(work.declined() && !work.retry() && rows.size() == 1,
                            "Memory refusal generated negative information");
                } finally { budget.release(held); }
            }
        } finally {
            check(budget.reservedBytes() == 0, "Interrupted assignment leaked");
            budget.closeMemory();
        }
    }

    // Every proposed count vector satisfies all earlier slot balances.
    // Each pass exposes a different Hall deficit in each component, and
    // all producer columns can fire together in the final assignment.
    private static void repeatedSeparation(int groups, int rounds, boolean reverse) {
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, () -> 0)
                .unitCompatibility((a, b) -> true);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var producers = new LinkedHashMap<Integer, Map<Integer, BigInteger>>();
        var inputs = new ArrayList<Input<Integer>>();
        int width = rounds + 2;
        for (int i = 0; i < groups; i++) {
            int group = reverse ? groups - 1 - i : i;
            int start = width * group;
            for (int j = 0; j < rounds; j++) {
                producers.put(start + j, Map.of(1 + group * rounds + j, ONE.negate()));
                inputs.add(pair(start + j, start + rounds));
            }
            inputs.add(pair(start + rounds + 1, start + rounds));
        }
        var solution = new BigInteger[1 + groups * rounds];
        Arrays.fill(solution, ONE);
        try (var work = new CapturedSlotMatching<>(producers,
                key -> key % width == rounds + 1 ? valueOf(rounds + 1) : ZERO, rows, budget)) {
            for (int i = 0; i < inputs.size(); i++)
                check(work.add(0, inputs.get(i), key -> {}) == i, "Slot identity");
            check(work.prepare(), "Prepare connected choices");
            while (!work.prepareStep(() -> -1)) {}
            for (int r = 0; r < rounds; r++) {
                var point = solution.clone();
                for (int i = 0; i < groups; i++) point[1 + i * rounds + r] = ZERO;
                check(feasible(rows, point), "Earlier cut invalidated another branch");
                work.begin(point);
                while (!work.step()) {}
                check(!work.declined() && work.retry(), "Abandoned a strictly separating round");
                check(!feasible(rows, point) && feasible(rows, solution), "Invalid new balance");
            }
            work.begin(solution);
            while (!work.step()) {}
            check(!work.declined() && !work.retry(), "Funded proposal declined");
            for (int i = 0; i < inputs.size(); i++) {
                var picks = new LinkedHashMap<Integer, BigInteger>();
                check(work.take(i, inputs.get(i), ONE, picks) && picks.equals(Map.of(0, ONE)),
                        "Original slot did not receive its producer");
            }
        } finally {
            check(budget.reservedBytes() == 0, "Leaked cuts");
            budget.closeMemory();
        }
    }

    private static Input<Integer> pair(int first, int other) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(first, 1), null, false),
                new Candidate<>(new Amount<>(other, 1), null, false)), InputMode.INDIVISIBLE);
    }

    private static void check(boolean condition, String detail) {
        if (!condition) throw new AssertionError(detail);
    }
}
