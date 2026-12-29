// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from LpStructureProbe-39961722a1e3; immutable original remains under tests/probes.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.*;

import static java.math.BigInteger.*;

public final class HistoricalLpStructureTest {
    private static int calls, cuts, points;
    private static long wholeWork, sharedWork, coldWork;

    private static BigInteger[] fill(int size, BigInteger value) {
        var array = new BigInteger[size];
        Arrays.fill(array, value);
        return array;
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000_000, 128L << 20, () -> false, () -> 0L);
    }

    private static void check(boolean value, String detail) {
        if (!value) throw new AssertionError(detail);
    }

    private static boolean valid(ExactLinearProgram.Constraint row, int mask) {
        var sum = ZERO;
        for (var term : row.terms().entrySet())
            if ((mask & (1 << term.getKey())) != 0) sum = sum.add(term.getValue());
        return sum.compareTo(row.upper()) <= 0;
    }

    private static List<ExactLinearProgram.Constraint> rows(Random random, int size) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int count = 2 + random.nextInt(10);
        for (int r = 0; r < count; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            var scale = r % 3 == 0 ? TEN.pow(new int[]{0, 35, 150, 250}[random.nextInt(4)]) : ONE;
            for (int i = 0; i < size; i++) {
                int value = random.nextInt(21) - 10;
                if (value != 0) terms.put(i, valueOf(value).multiply(scale));
            }
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(21) - 10).multiply(scale)));
        }
        return rows;
    }

    private static void compare(CountLpLearning.Result whole, CountLpLearning.Result shared, String label) {
        check((whole == null) == (shared == null), "unexpected missing result " + label);
        if (whole == null) return;
        check(whole.numericalInfeasible == shared.numericalInfeasible, "numeric status " + label);
        check(Arrays.equals(whole.point, shared.point), "point mismatch " + label);
        check(Objects.equals(whole.cut, shared.cut), "handoff changed exact explanation " + label);
    }

    static void verify(CountLpLearning.Cut cut, int size, List<ExactLinearProgram.Constraint> rows) {
        var proof = new CountProof.Derivation("metadata", size, rows.stream().map(CountProof::row).toList(),
                List.of(new CountProof.Combination(cut.parents(), cut.divisor(), CountProof.row(cut.row()))));
        check(CountProof.verify(proof, 2_000_000) == CountProof.Verdict.VERIFIED, "invalid proof");
    }

    static void exact(CountLpLearning.Result result, int size, List<ExactLinearProgram.Constraint> rows) {
        if (result == null || result.cut == null) return;
        cuts++;
        var cut = result.cut;
        verify(cut, size, rows);
        // The explanation must hold outside this branch's fixings as well.
        choices: for (int mask = 0; mask < (1 << size); mask++) {
            for (var row : rows) if (!valid(row, mask)) continue choices;
            points++;
            check(valid(cut.row(), mask), "global point rejected");
        }
    }

    private static CountLpLearning.Result continued(CountLpLearning.Session session,
            List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, PlanningBudget budget) {
        CountLpLearning.Result result;
        do { result = LpTurns.visit(budget, () -> session.solve(rows, low, high, budget)); }
        while (session.pending());
        return result;
    }

    private static void random() {
        var random = new Random(10580863);
        for (int sample = 0; sample < 1200; sample++) {
            int size = 2 + random.nextInt(7);
            var rows = rows(random, size);
            var whole = budget();
            var shared = budget();
            var cold = budget();
            try (var direct = new CountLpLearning.Session(false); var sliced = new CountLpLearning.Session(false)) {
                for (int step = 0; step < 10; step++) {
                    if (step == 4 || step == 8) {
                        var row = rows.get(0);
                        var rhs = step == 4 ? row.upper() : row.upper().add(ONE);
                        rows.set(0, new ExactLinearProgram.Constraint(row.terms(), rhs));
                    }
                    if (step == 6) Collections.reverse(rows);
                    var low = fill(size, ZERO);
                    var high = fill(size, ONE);
                    for (int i = 0; i < size; i++) if (random.nextInt(3) == 0)
                        low[i] = high[i] = valueOf(random.nextInt(2));
                    try (var fresh = new CountLpLearning.Session(false);
                         var reference = fresh.solve(rows, low, high, cold);
                         var a = direct.solve(rows, low, high, whole);
                         var b = continued(sliced, rows, low, high, shared)) {
                        calls++;
                        compare(a, b, "sample=" + sample + " step=" + step);
                        // Starting cold can change pivot order. Check both explanations on the current rows.
                        exact(reference, size, rows);
                        exact(b, size, rows);
                    }
                }
            }
            wholeWork += whole.nodes();
            sharedWork += shared.nodes();
            coldWork += cold.nodes();
            check(whole.reservedBytes() == 0 && shared.reservedBytes() == 0 && cold.reservedBytes() == 0, "leak");
        }
        check(cuts > 0 && points > 0, "missing cut coverage");
    }

    private static void lifecycle() {
        var rows = rows(new Random(54), 12);
        var low = fill(12, ZERO);
        var high = fill(12, ONE);
        for (int bytes = 4096; bytes <= 1048576; bytes = bytes * 3 / 2) {
            var whole = new PlanningBudget(0, 10_000_000, bytes, () -> false, () -> 0L);
            var shared = new PlanningBudget(0, 10_000_000, bytes, () -> false, () -> 0L);
            try (var direct = new CountLpLearning.Session(false); var sliced = new CountLpLearning.Session(false)) {
                for (int step = 0; step < 3; step++) {
                    try (var a = direct.solve(rows, low, high, whole); var b = continued(sliced, rows, low, high, shared)) {
                        exact(a, 12, rows);
                        exact(b, 12, rows);
                    }
                }
            }
            check(whole.reservedBytes() == 0 && shared.reservedBytes() == 0, "memory leak");
        }
        int cancelled = 0;
        for (int after : new int[]{0, 1, 2, 5, 10, 50, 100, 200, 500}) {
            var enabled = new AtomicBoolean();
            var checkpoints = new AtomicInteger();
            var budget = new PlanningBudget(0, 10_000_000, 128L << 20,
                    () -> enabled.get() && checkpoints.incrementAndGet() > after, () -> 0L);
            try (var session = new CountLpLearning.Session(false)) {
                try (var result = session.solve(rows, low, high, budget)) { exact(result, 12, rows); }
                enabled.set(true);
                try (var result = continued(session, rows, low, high, budget)) { exact(result, 12, rows); }
                catch (CancellationException expected) {
                    check(budget.reservedBytes() == 0, "cancel before close");
                    cancelled++;
                }
            }
            check(budget.reservedBytes() == 0, "cancel leak");
        }
        check(cancelled > 0, "cancellation untested");
        for (long work : new long[]{1, 1023, 1024, 1100, 1500, 2000, 5000, 10000}) {
            var budget = new PlanningBudget(0, work, 128L << 20, () -> false, () -> 0L);
            try (var session = new CountLpLearning.Session(false);
                 var result = continued(session, rows, low, high, budget)) {
                exact(result, 12, rows);
            } catch (PlanningBudget.Exhausted stop) {
                check(stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong limit");
            }
            check(budget.reservedBytes() == 0, "request stop leak");
        }
        var first = budget();
        var second = budget();
        try (var session = new CountLpLearning.Session(false)) {
            try (var result = session.solve(rows, low, high, first)) { exact(result, 12, rows); }
            try (var result = session.solve(rows, low, high, second)) { exact(result, 12, rows); }
            check(first.reservedBytes() == 0, "order switch retained old memory");
        }
        check(second.reservedBytes() == 0, "new order leak");
    }

    public static void main(String[] args) {
        random();
        lifecycle();
        System.out.println("calls=" + calls + " cuts=" + cuts + " feasiblePoints=" + points +
                " coldWork=" + coldWork + " wholeWork=" + wholeWork + " handoffWork=" + sharedWork);
    }
}
