// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

/** WarmBasisProbe's two scale streams and the projected and medium binary populations. */
public final class HistoricalWarmBasisTest {
    private static int verified;

    private static BigInteger[] fill(int n, BigInteger value) {
        var result = new BigInteger[n];
        Arrays.fill(result, value);
        return result;
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 128L << 20, () -> false, () -> 0L);
    }

    private static void released(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("retained request memory");
    }

    private static void compare(CountNumericRelaxation.Session session, List<ExactLinearProgram.Constraint> rows,
                                BigInteger[] cost, PlanningBudget budget) {
        var cold = CountNumericRelaxation.solve(cost.length, rows, cost, budget);
        var warm = session.solve(cost.length, rows, cost, budget);
        var c = AlternatingBasisTest.objective(rows, cost, cold);
        var w = AlternatingBasisTest.objective(rows, cost, warm);
        if (Math.abs(c - w) > 1e-6 * (1 + Math.abs(c) + Math.abs(w))) {
            throw new AssertionError("basis objective " + c + " vs " + w);
        }
    }

    private static Map<Integer, BigInteger> terms(Random random, int n, BigInteger scale) {
        var terms = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            int value = random.nextInt(11) - 5;
            if (value != 0) terms.put(i, valueOf(value).multiply(scale));
        }
        return terms;
    }

    private static void numeric() {
        var random = new Random(16183019);
        for (int test = 0; test < 300; test++) {
            int n = 2 + random.nextInt(7), m = 3 + random.nextInt(9);
            var initial = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < m; r++) {
                initial.add(new ExactLinearProgram.Constraint(terms(random, n, ONE), valueOf(3 + random.nextInt(10))));
            }
            for (int i = 0; i < n; i++) initial.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
            var cost = new BigInteger[n];
            for (int i = 0; i < n; i++) cost[i] = valueOf(random.nextInt(9) - 4);
            var budget = budget(100_000_000);
            try (var session = new CountNumericRelaxation.Session()) {
                for (int step = 0; step < 20; step++) {
                    var rows = new ArrayList<ExactLinearProgram.Constraint>();
                    for (int r = 0; r < initial.size(); r++) {
                        var base = initial.get(r);
                        var rhs = r >= m ? random.nextInt(5) == 0 ? ZERO : ONE
                                : base.upper().add(valueOf(random.nextInt(7) - 3));
                        rows.add(new ExactLinearProgram.Constraint(base.terms(), rhs));
                    }
                    compare(session, rows, cost, budget);
                }
            }
            released(budget);
        }
    }

    private static void scaledCuts(int... powers) {
        var random = new Random(372775);
        int before = verified;
        for (int test = 0; test < 500; test++) {
            int n = 3 + random.nextInt(5), m = 3 + random.nextInt(8);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < m; r++) {
                var scale = r % 3 == 0 ? TEN.pow(powers[test % powers.length]) : ONE;
                var rhs = valueOf(random.nextInt(17) - 5).multiply(scale);
                rows.add(new ExactLinearProgram.Constraint(terms(random, n, scale), rhs));
            }
            var budget = budget(100_000_000);
            try (var session = new CountLpLearning.Session(false)) {
                for (int step = 0; step < 12; step++) {
                    var lo = fill(n, ZERO);
                    var hi = fill(n, ONE);
                    for (int i = 0; i < n; i++) if (random.nextInt(3) == 0) lo[i] = hi[i] = valueOf(random.nextInt(2));
                    try (var result = session.solve(rows, lo, hi, budget)) {
                        if (result == null || result.cut == null) continue;
                        HistoricalLpStructureTest.exact(result, n, rows);
                        verified++;
                    }
                }
            }
            released(budget);
        }
        if (verified == before) throw new AssertionError("no lifted cuts exercised");
        System.out.println("powers=" + Arrays.toString(powers) + " global cuts=" + (verified - before));
    }

    private static void projected(boolean planted) {
        var random = new Random(planted ? 2100443 : 1981506);
        int calls = 0;
        long coldWork = 0, warmWork = 0;
        for (int sample = 0; sample < (planted ? 18 : 9); sample++) {
            int n = 24 << (sample % 3);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            var target = fill(n, ZERO);
            if (planted) for (int i = 0; i < n; i++) target[i] = valueOf(random.nextInt(2));
            for (int r = 0; r < n; r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                long rhs = planted ? random.nextInt(6) : 0;
                for (int i = 0; i < n; i++) {
                    if (planted ? random.nextInt(4) != 0 : !random.nextBoolean()) continue;
                    int a = planted ? random.nextInt(17) - 8 : -1 - random.nextInt(9);
                    if (a != 0) terms.put(i, valueOf(a));
                    rhs += planted ? a * target[i].intValueExact() : a;
                }
                rows.add(new ExactLinearProgram.Constraint(terms, valueOf(planted ? rhs : -Math.max(10, -rhs / 3))));
            }
            var objective = new TreeMap<Integer, BigInteger>();
            long capacity = planted ? 5 : 0;
            for (int i = 0; i < n; i++) {
                int cost = 1 + random.nextInt(31);
                objective.put(i, valueOf(cost));
                capacity += planted ? cost * target[i].intValueExact() : cost;
            }
            rows.add(new ExactLinearProgram.Constraint(objective, valueOf(planted ? capacity : capacity * 4 / 5)));
            var cold = budget(planted ? 100_000_000 : 200_000_000);
            var warm = budget(planted ? 100_000_000 : 200_000_000);
            try (var retained = new CountLpLearning.Session(false)) {
                for (int step = 0; step < 40; step++) {
                    var lo = fill(n, ZERO);
                    var hi = fill(n, ONE);
                    if (planted) {
                        for (int i = 0; i < step % 20; i++) lo[i] = hi[i] = target[i];
                    } else lo[n - 1] = hi[n - 1] = valueOf(step % 2);
                    try (var fresh = new CountLpLearning.Session(false);
                         var a = fresh.solve(rows, lo, hi, cold);
                         var b = retained.solve(rows, lo, hi, warm)) {
                        if (a == null || b == null || a.numericalInfeasible != b.numericalInfeasible) {
                            throw new AssertionError("inconsistent projected status at " + sample + "/" + step);
                        }
                        if (planted && b.numericalInfeasible) throw new AssertionError("planted witness excluded");
                        checkLift(a, rows, lo, hi);
                        checkLift(b, rows, lo, hi);
                    }
                    calls++;
                }
            }
            released(cold);
            released(warm);
            coldWork += cold.searchWork();
            warmWork += warm.searchWork();
        }
        System.out.println("planted=" + planted + " calls=" + calls + " cold=" + coldWork + " warm=" + warmWork);
    }

    private static void checkLift(CountLpLearning.Result result, List<ExactLinearProgram.Constraint> rows,
                                  BigInteger[] lo, BigInteger[] hi) {
        if (result.cut != null) {
            HistoricalLpStructureTest.verify(result.cut, lo.length, rows);
            verified++;
        }
        if (result.point == null) return;
        for (int i = 0; i < lo.length; i++) {
            double x = result.point[i];
            if (!Double.isFinite(x) || x < lo[i].doubleValue() - 1e-6 || x > hi[i].doubleValue() + 1e-6) {
                throw new AssertionError("coordinate lifted outside its original domain");
            }
        }
    }

    private static List<ExactLinearProgram.Constraint> box(long rhs) {
        return List.of(new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, valueOf(3)), valueOf(rhs)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), ONE));
    }

    private static void transitions() {
        var cost = new BigInteger[]{valueOf(3), valueOf(4)};
        var budget = budget(100_000_000);
        var next = budget(100_000_000);
        try (var session = new CountNumericRelaxation.Session()) {
            compare(session, box(4), cost, budget);
            compare(session, box(3), cost, budget);
            var changed = new ArrayList<>(box(3));
            changed.set(0, new ExactLinearProgram.Constraint(Map.of(0, valueOf(3), 1, valueOf(3)), valueOf(3)));
            compare(session, changed, cost, budget);
            var otherCost = new BigInteger[]{valueOf(4), valueOf(3)};
            compare(session, changed, otherCost, budget);
            changed.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ZERO));
            compare(session, changed, otherCost, budget);
            Collections.reverse(changed);
            compare(session, changed, otherCost, budget);
            // Drive non-finite arithmetic through an ordinary RHS update.
            var invalid = new ArrayList<>(changed);
            invalid.set(0, new ExactLinearProgram.Constraint(changed.get(0).terms(), ONE.shiftLeft(2048)));
            if (session.solve(2, invalid, otherCost, budget) != null) throw new AssertionError("non-finite bound");
            compare(session, changed, otherCost, budget);
            compare(session, box(2), cost, next);
            released(budget);
        }
        released(next);
        for (int after : new int[]{0, 1, 2, 5, 10, 30, 100, 300}) {
            var enabled = new AtomicBoolean();
            var checks = new AtomicInteger();
            var stopping = new PlanningBudget(0, 10_000_000, 8L << 20,
                    () -> enabled.get() && checks.incrementAndGet() > after, () -> 0L);
            try (var session = new CountNumericRelaxation.Session()) {
                session.solve(2, box(4), cost, stopping);
                enabled.set(true);
                try {
                    var result = session.solve(2, box(2), cost, stopping);
                    if (checks.get() > after) throw new AssertionError("ignored cancellation");
                    AlternatingBasisTest.objective(box(2), cost, result);
                } catch (CancellationException expected) { released(stopping); }
            }
            released(stopping);
        }
        for (long units : new long[]{1, 16, 32, 128, 1024}) {
            try (var session = new CountNumericRelaxation.Session()) {
                session.solve(2, box(4), cost, budget);
                var result = new CountNumericRelaxation.Result[1];
                var rows = box(1);
                CountFrontierChecks.finish(budget, units, () -> {
                    result[0] = session.solve(2, rows, cost, budget);
                    return !session.pending();
                });
                AlternatingBasisTest.objective(rows, cost, result[0]);
            }
            released(budget);
        }
        for (long memory : new long[]{1024, 4096, 8192, 16384, 65536}) {
            var tight = new PlanningBudget(0, 1_000_000, memory, () -> false, () -> 0L);
            try (var session = new CountLpLearning.Session(false)) {
                for (int rhs : new int[]{4, 3}) {
                    var rows = box(rhs);
                    try (var r = session.solve(rows, fill(2, ZERO), fill(2, ONE), tight)) {
                        HistoricalLpStructureTest.exact(r, 2, rows);
                    }
                }
            }
            released(tight);
        }
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate()));
        try (var session = new CountLpLearning.Session(false)) {
            for (int step = 0; step < 4; step++) {
                int n = step == 3 ? 3 : 2;
                var lo = fill(n, ZERO);
                var hi = fill(n, ONE);
                try (var result = session.solve(rows, lo, hi, budget)) {
                    if (result == null) throw new AssertionError("lost supported box");
                    checkLift(result, rows, lo, hi);
                }
                if (step >= 2) continue;
                var offset = valueOf(1_000_000_000_000L);
                var lower = step == 0 ? hi : fill(n, offset);
                var upper = step == 0 ? hi : fill(n, offset.add(ONE));
                try (var skipped = session.solve(rows, lower, upper, budget)) {
                    if (skipped != null) throw new AssertionError("borrowed stale binary proposal");
                }
            }
        }
        released(budget);
    }

    public static void main(String[] args) {
        numeric();
        scaledCuts(35, 70);
        scaledCuts(35, 70, 150, 250);
        projected(true);
        projected(false);
        transitions();
        System.out.println("numerical comparisons=6000 checked global cuts=" + verified);
    }
}
