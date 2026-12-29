// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

/** Replay branch-local LP suggestions as global integer cuts over the original rows. */
public final class HistoricalProductionCutsTest {
    private static int cuts;

    private static BigInteger[] fill(int n, BigInteger value) {
        var result = new BigInteger[n];
        Arrays.fill(result, value);
        return result;
    }

    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, bytes, () -> false, () -> 0L);
    }

    private static void released(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("LP workspace leaked");
    }

    private static void population() {
        var random = new Random(61993489);
        int declined = 0;
        for (int sample = 0; sample < 6000; sample++) {
            int n = 2 + random.nextInt(8), m = 2 + random.nextInt(18), plant = random.nextInt(1 << n);
            var lo = fill(n, ZERO);
            var hi = fill(n, ONE);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < m; r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                var scale = r % 3 == 0 ? TEN.pow(35) : sample % 9 == 0 ? TEN.pow(70) : ONE;
                var rhs = valueOf(random.nextInt(9) - (sample % 4 == 0 ? 6 : 0)).multiply(scale);
                for (int i = 0; i < n; i++) {
                    int v = random.nextInt(21) - 10;
                    if (v == 0) continue;
                    var a = valueOf(v).multiply(scale);
                    terms.put(i, a);
                    if (sample % 4 != 0 && (plant & (1 << i)) != 0) rhs = rhs.add(a);
                }
                rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            }
            for (int i = 0; i < n; i++) if (random.nextInt(4) == 0) lo[i] = hi[i] = valueOf(random.nextInt(2));
            var budget = budget(2_000_000, 64L << 20);
            try (var owner = new CountLpLearning.Session(false);
                 var result = owner.solve(rows, lo, hi, budget)) {
                if (result == null) declined++;
                else if (result.cut != null) {
                    HistoricalLpStructureTest.exact(result, n, rows);
                    cuts++;
                }
            } finally { released(budget); }
        }
        if (cuts == 0) throw new AssertionError("no lifted explanations");
        System.out.println("random models=6000 cuts=" + cuts + " declined=" + declined);
    }

    private static void mixed() {
        for (int exponent : new int[]{0, 1, 10, 35, 70, 120, 150, 200}) {
            var scale = TEN.pow(exponent);
            var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, scale, 1, scale.negate()), ZERO),
                    new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate()));
            var high = fill(3, ONE);
            high[1] = ZERO;
            var budget = budget(2_000_000, 64L << 20);
            try (var owner = new CountLpLearning.Session(false);
                 var result = owner.solve(rows, fill(3, ZERO), high, budget)) {
                if (result == null || !result.numericalInfeasible) throw new AssertionError("missed contradiction " + exponent);
                if (exponent <= 150 && result.cut == null) throw new AssertionError("lost reconstruction " + exponent);
                HistoricalLpStructureTest.exact(result, 3, rows);
                System.out.println("exponent=" + exponent + " global cut=" + (result.cut != null));
            } finally { released(budget); }
        }
    }

    private static void boundaries() {
        var one = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO));
        for (int kind = 0; kind < 6; kind++) {
            var low = fill(3, ZERO);
            var high = fill(3, ONE);
            switch (kind) {
                case 0 -> low[0] = ONE.negate();
                case 1 -> high[0] = TWO;
                case 2 -> low[0] = high[0] = TEN.pow(70);
                case 3 -> high[0] = null;
                case 4 -> Arrays.fill(low, ONE);
                case 5 -> low[0] = TWO;
            }
            var budget = budget(100_000, 1L << 20);
            try (var owner = new CountLpLearning.Session(false);
                 var result = owner.solve(one, low, high, budget)) {
                if (result != null) throw new AssertionError("invalid or fixed Boolean box " + kind);
            } finally { released(budget); }
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int r = 0; r < 40; r++) {
            var terms = new TreeMap<Integer, BigInteger>();
            for (int i = 0; i < 20; i++) terms.put(i, valueOf((i + r) % 19 - 9));
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(r % 8 - 2)));
        }
        for (int after : new int[]{0, 1, 10, 100, 1000}) for (long memory : new long[]{1024, 8192, 65536, 1048576}) {
            var calls = new AtomicInteger();
            var budget = new PlanningBudget(0, 100_000, memory, () -> calls.incrementAndGet() > after, () -> 0L);
            try (var owner = new CountLpLearning.Session(false);
                 var result = owner.solve(rows, fill(20, ZERO), fill(20, ONE), budget)) {
                if (calls.get() > after || memory == 1024 && result != null) throw new AssertionError("admission failure");
            } catch (CancellationException expected) {
                if (calls.get() <= after) throw expected;
            } finally { released(budget); }
        }
        for (long work : new long[]{1, 17, 64, 1024, 8192}) {
            var budget = budget(work, 1L << 20);
            try (var owner = new CountLpLearning.Session(false);
                 var result = owner.solve(rows, fill(20, ZERO), fill(20, ONE), budget)) {
                if (result != null && result.cut != null) HistoricalLpStructureTest.verify(result.cut, 20, rows);
            } catch (PlanningBudget.Exhausted stop) {
                if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            } finally { released(budget); }
        }
        var dense = new ArrayList<ExactLinearProgram.Constraint>();
        var terms = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < 128; i++) terms.put(i, valueOf(i % 3 - 1));
        for (int r = 0; r < 512; r++) dense.add(new ExactLinearProgram.Constraint(terms, valueOf(r % 4)));
        var budget = budget(1_000_000, 64L << 20);
        var lo = fill(128, ZERO);
        var hi = fill(128, ONE);
        try (var owner = new CountLpLearning.Session(false)) {
            CountFrontierChecks.finish(budget, 1024, () -> {
                try (var result = owner.solve(dense, lo, hi, budget)) {
                    if (result != null && result.cut != null) HistoricalLpStructureTest.verify(result.cut, 128, dense);
                    return !owner.pending();
                }
            });
        } finally { released(budget); }

        var interrupt = budget(100_000, 64L << 20);
        Thread.currentThread().interrupt();
        try (var owner = new CountLpLearning.Session(false);
             var ignored = owner.solve(one, fill(3, ZERO), fill(3, ONE), interrupt)) {
            throw new AssertionError("thread interruption ignored");
        } catch (CancellationException expected) {
            released(interrupt);
        } finally { Thread.interrupted(); }
    }

    public static void main(String[] args) {
        population();
        mixed();
        boundaries();
    }
}
