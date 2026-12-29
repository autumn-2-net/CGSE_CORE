// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

import static java.math.BigInteger.*;

/** Small boxes and the original wide fixed columns from the finite and deferred hint probes. */
public final class HistoricalFiniteHintTest {
    private static int sat, unsat, points, certificates;
    private static long assignments;

    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}

    private static BigInteger[] fill(int n, BigInteger value) {
        var result = new BigInteger[n];
        Arrays.fill(result, value);
        return result;
    }

    private static PlanningBudget budget(long work) {
        return new PlanningBudget(0, work, 128L << 20, () -> false, () -> 0L);
    }

    private static void released(PlanningBudget budget) {
        if (budget.reservedBytes() != 0) throw new AssertionError("unreleased hint workspace");
    }

    private static Model box(Random random, int n, boolean planted) {
        int free = 2 + random.nextInt(4);
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        var witness = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            lo[i] = valueOf(random.nextInt(8));
            int width = i < free ? 1 + random.nextInt(3) : 0;
            hi[i] = lo[i].add(valueOf(width));
            witness[i] = lo[i].add(valueOf(i < free ? random.nextInt(width + 1) : 0));
        }
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // The original population draws a new stop condition on every iteration.
        for (int r = 0; r < 3 + random.nextInt(8); r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var total = ZERO;
            var scale = r % 3 == 0 ? TEN.pow(new int[]{0, 35, 70, 150, 250}[random.nextInt(5)]) : ONE;
            for (int i = 0; i < n; i++) {
                int v = r == 0 ? 1 + random.nextInt(9) : i < free ? random.nextInt(19) - 9 : 0;
                if (v == 0) continue;
                var c = valueOf(v).multiply(scale);
                terms.put(i, c);
                total = total.add(c.multiply(witness[i]));
            }
            int slack = planted ? random.nextInt(8) : random.nextInt(17) - 12;
            rows.add(new ExactLinearProgram.Constraint(terms, total.add(valueOf(slack).multiply(scale))));
        }
        return new Model(rows, lo, hi);
    }

    private static boolean feasible(Model m, BigInteger[] x, int i) {
        if (i < x.length && !m.low[i].equals(m.high[i])) {
            for (x[i] = m.low[i]; x[i].compareTo(m.high[i]) <= 0; x[i] = x[i].add(ONE)) {
                if (feasible(m, x, i + 1)) return true;
            }
            return false;
        }
        assignments++;
        for (var row : m.rows) {
            var sum = ZERO;
            for (var t : row.terms().entrySet()) sum = sum.add(t.getValue().multiply(x[t.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static double[] project(Model m, PlanningBudget budget, long turn) {
        try (var owner = new CountLpHint.Session()) {
            CountLpHint.Result result;
            if (turn == 0) {
                result = owner.start(m.rows, m.low, m.high, budget);
                while (owner.pending()) result = owner.resume();
            } else {
                var saved = new CountLpHint.Result[1];
                CountFrontierChecks.finish(budget, turn, () -> {
                    saved[0] = owner.pending() ? owner.resume() : owner.start(m.rows, m.low, m.high, budget);
                    return !owner.pending();
                });
                result = saved[0];
            }
            if (result == null) return null;
            try (var completed = result) {
                var x = completed.point;
                for (int i = 0; i < x.length; i++) {
                    if (!Double.isFinite(x[i]) || x[i] < m.low[i].doubleValue() - 1e-6 ||
                            x[i] > m.high[i].doubleValue() + 1e-6) throw new AssertionError("coordinate outside box");
                }
                for (var row : m.rows) {
                    double sum = 0, norm = 1 + Math.abs(row.upper().doubleValue());
                    for (var t : row.terms().entrySet()) {
                        double value = t.getValue().doubleValue() * x[t.getKey()];
                        sum += value;
                        norm += Math.abs(value);
                    }
                    if (sum > row.upper().doubleValue() + norm * 1e-6) throw new AssertionError("infeasible projected point");
                }
                return x.clone();
            }
        } finally { released(budget); }
    }

    private static double[] compare(Model model, long work, int turn) {
        var direct = budget(work);
        var resumed = budget(work);
        var a = project(model, direct, 0);
        var b = project(model, resumed, turn);
        if (!Arrays.equals(a, b) || direct.searchWork() != resumed.searchWork()) {
            throw new AssertionError("projection changed on handoff " + direct.searchWork() + "/" + resumed.searchWork());
        }
        if (a != null) points++;
        return a;
    }

    private static void projectionPopulations() {
        var random = new Random(3060327);
        for (int i = 0; i < 1500; i++) {
            var m = box(random, 7, i % 2 == 0);
            var point = compare(m, 10_000_000, 1);
            var budget = budget(10_000_000);
            try (var owner = new CountLpLearning.Session(true);
                 var result = owner.solve(m.rows, m.low, m.high, budget)) {
                if (!Arrays.equals(point, result == null ? null : result.point)) {
                    throw new AssertionError("finite domains and hint disagree " + i);
                }
            } finally { released(budget); }
        }
        random = new Random(639713);
        for (int sample = 0; sample < 500; sample++) {
            int n = 2 + random.nextInt(7);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < 5; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    int a = random.nextInt(9) - 4;
                    if (a != 0) terms.put(i, valueOf(a));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(25) - 12)));
            }
            compare(new Model(rows, fill(n, ZERO), fill(n, valueOf(3))), 20_000_000, 1);
        }
        if (points == 0) throw new AssertionError("no numerical proposal observed");
    }

    private static void integerBoxes(boolean noisy) {
        var random = new Random(noisy ? 426033 : 551239);
        for (int sample = 0; sample < (noisy ? 300 : 1200); sample++) {
            int n = !noisy && sample < 600 ? 129 + sample % 3 : 7;
            var m = box(random, n, sample % 2 == 0);
            boolean possible = feasible(m, m.low.clone(), 0);
            var budget = budget(10_000_000);
            try (var engine = new CountLcg(m.rows, m.low, m.high, budget, true)) {
                if (noisy) {
                    var noise = new double[n];
                    for (int i = 0; i < n; i++) noise[i] = switch ((sample + i) % 6) {
                        case 0 -> Double.NaN;
                        case 1 -> Double.POSITIVE_INFINITY;
                        case 2 -> Double.NEGATIVE_INFINITY;
                        case 3 -> 1e40;
                        case 4 -> -1e40;
                        default -> random.nextDouble() * 20;
                    };
                    engine.guide(noise);
                }
                CountFrontierChecks.finish(budget, 1, engine::step);
                var x = HistoricalCountAssertions.retained(m.rows, m.low, m.high, engine);
                if ((x != null) != possible || engine.infeasible() == possible) {
                    throw new AssertionError("integer oracle mismatch sample " + sample + " noisy=" + noisy);
                }
                if (x == null) unsat++; else sat++;
                if (engine.certificate() != null) {
                    if (HistoricalCountAssertions.replay(m.rows, m.low, m.high, engine.certificate(), 10_000_000)
                            != CountProof.Verdict.VERIFIED) throw new AssertionError("foreign or invalid proof");
                    certificates++;
                }
            } finally { released(budget); }
        }
    }

    private static Model pigeon(int p, int h) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < p; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < h; j++) terms.put(i * h + j, ONE.negate());
            rows.add(new ExactLinearProgram.Constraint(terms, ONE.negate()));
        }
        for (int j = 0; j < h; j++) for (int i = 0; i < p; i++) for (int k = i + 1; k < p; k++) {
            rows.add(new ExactLinearProgram.Constraint(Map.of(i * h + j, ONE, k * h + j, ONE), ONE));
        }
        var high = fill(p * h + 1, ONE);
        high[p * h] = TWO;
        return new Model(rows, fill(high.length, ZERO), high);
    }

    private static void interrupted(Model model, boolean integer, long cap, int after) {
        var calls = new AtomicInteger();
        var budget = new PlanningBudget(0, cap, 128L << 20,
                () -> after >= 0 && calls.incrementAndGet() > after, () -> 0L);
        try {
            if (!integer) {
                project(model, budget, 1);
            } else try (var solver = new CountLcg(model.rows, model.low, model.high, budget)) {
                CountFrontierChecks.finish(budget, 1024, solver::step);
                HistoricalCountAssertions.result(model.rows, model.low, model.high, solver.counts(), solver.infeasible());
            }
            if (after >= 0 && calls.get() > after) throw new AssertionError("missed cancellation");
        } catch (PlanningBudget.Exhausted exhausted) {
            if (exhausted.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw exhausted;
        } catch (CancellationException stopped) {
            if (after < 0 || calls.get() <= after) throw stopped;
        } finally { released(budget); }
    }

    private static void boundaries() {
        var m = box(new Random(32), 137, true);
        for (int memory : new int[]{1, 1024, 4096, 8192, 65536, 100000, 200000, 1000000, 10000000}) {
            project(m, new PlanningBudget(0, 10_000_000, memory, () -> false, () -> 0L), 1);
        }
        for (int units : new int[]{1, 100, 1023, 1024, 1050, 1100, 1500, 3000, 10000, 32768, 131072, 262144}) {
            compare(m, 10_000_000, units);
            if (units <= 32768) {
                interrupted(m, true, units, -1);
                interrupted(m, false, units, -1);
            }
        }
        for (int after : new int[]{0, 1, 5, 10, 50, 100, 200, 500, 1000, 2500, 10000}) {
            interrupted(m, true, 10_000_000, after);
            interrupted(m, false, 10_000_000, after);
        }
        var high = m.high.clone();
        high[0] = null;
        if (project(new Model(m.rows, m.low, high), budget(10_000_000), 1) != null) {
            throw new AssertionError("unbounded endpoint borrowed a finite hint");
        }
        var bad = List.of(new ExactLinearProgram.Constraint(Map.of(999, ONE), ONE));
        if (project(new Model(bad, m.low, m.high), budget(10_000_000), 1) != null) {
            throw new AssertionError("invalid column");
        }
        var small = new Model(List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate()), ONE.negate()),
                new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE), valueOf(3))), fill(2, ZERO), fill(2, valueOf(3)));
        for (int units : new int[]{1, 1023, 1024, 8192}) compare(small, 20_000_000, units);
        if (project(small, new PlanningBudget(0, 20_000_000, 1, () -> false, () -> 0L), 1) != null) {
            throw new AssertionError("memory refusal returned a point");
        }
        high[0] = ONE.shiftLeft(31);
        project(new Model(m.rows, m.low, high), budget(10_000_000), 1);
        var wide = small.high.clone();
        wide[0] = ONE.shiftLeft(40);
        project(new Model(small.rows, small.low, wide), budget(20_000_000), 1);
    }

    private static void deferred() {
        var m = pigeon(7, 6);
        for (int after : new int[]{0, 1, 5, 20, 100, 500, 2000, 5000}) interrupted(m, true, 20_000_000, after);
        for (long cap : new long[]{1, 100, 1024, 2000, 5000, 20000}) interrupted(m, true, cap, -1);
        var budget = budget(20_000_000);
        try (var search = new CountLcg(m.rows, m.low, m.high, budget, true)) {
            int visits = CountFrontierChecks.finish(budget, 1024, search::step);
            if (visits == 0 || HistoricalCountAssertions.retained(m.rows, m.low, m.high, search) != null ||
                    !search.infeasible() || HistoricalCountAssertions.replay(m.rows, m.low, m.high,
                    search.certificate(), 20_000_000) != CountProof.Verdict.VERIFIED) {
                throw new AssertionError("pigeonhole conflict not certified");
            }
        } finally { released(budget); }
        var wide = pigeon(18, 9);
        compare(new Model(wide.rows.subList(0, 1000), wide.low, wide.high), 20_000_000, 1024);
    }

    public static void main(String[] args) {
        projectionPopulations();
        integerBoxes(false);
        integerBoxes(true);
        System.out.println("projected points=" + points + " assignments=" + assignments + " sat=" + sat +
                " unsat=" + unsat + " certificates=" + certificates);
        boundaries();
        deferred();
    }
}
