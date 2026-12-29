// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** The two archived LazyLcgProbe variants, with independent domain and certificate checks. */
public final class HistoricalLazyLcgTest {
    private int systems, sat, unsat, proofs, pauses, checkedBoxes;
    private long work;
    private final boolean locked;

    private HistoricalLazyLcgTest(boolean locked) { this.locked = locked; }

    public static void main(String[] args) {
        new HistoricalLazyLcgTest(false).run();
        new HistoricalLazyLcgTest(true).run();
    }

    private static BigInteger b(long x) { return BigInteger.valueOf(x); }

    private static ExactLinearProgram.Constraint row(long rhs, long... a) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < a.length; i++) if (a[i] != 0) terms.put(i, b(a[i]));
        return new ExactLinearProgram.Constraint(terms, b(rhs));
    }

    private static final class Envelope {
        final BigInteger[] min, max;

        Envelope(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {
            min = new BigInteger[low.length];
            max = new BigInteger[low.length];
            enumerate(rows, low, high, new BigInteger[low.length], 0);
        }

        void enumerate(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high,
                       BigInteger[] point, int position) {
            if (position < point.length) {
                for (var value = low[position]; value.compareTo(high[position]) <= 0; value = value.add(BigInteger.ONE)) {
                    point[position] = value;
                    enumerate(rows, low, high, point, position + 1);
                }
                return;
            }
            for (var row : rows) {
                BigInteger sum = BigInteger.ZERO;
                for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(point[e.getKey()]));
                if (sum.compareTo(row.upper()) > 0) return;
            }
            for (int i = 0; i < point.length; i++) {
                min[i] = min[i] == null ? point[i] : min[i].min(point[i]);
                max[i] = max[i] == null ? point[i] : max[i].max(point[i]);
            }
        }

        boolean feasible() { return min[0] != null; }

        void check(CountModelViews.Domains box) {
            for (int i = 0; i < min.length; i++) {
                if (box.lower(i).compareTo(min[i]) > 0 || box.upper(i) != null && box.upper(i).compareTo(max[i]) < 0)
                    throw new AssertionError("A shared bound removed a feasible value at column " + i);
            }
        }
    }

    private CountLcg solver(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi,
                            PlanningBudget budget) {
        var search = new CountLcg(rows, lo, hi, budget, true);
        if (locked) search.lockBranching();
        return search;
    }

    private void sample(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi,
                        boolean feasible, Envelope oracle) {
        systems++;
        var budget = new PlanningBudget(0, 8_000_000, 128L << 20, () -> false, System::nanoTime);
        try (var solver = solver(rows, lo, hi, budget)) {
            // Learned rows may outnumber the input rows. Check the root facts
            // actually transferable to siblings against every feasible point.
            pauses += CountFrontierChecks.finish(budget, 1024, () -> {
                long before = solver.rootVersion();
                boolean done = solver.step();
                if (feasible && oracle != null && before != solver.rootVersion()) {
                    oracle.check(solver.rootBox());
                    checkedBoxes++;
                }
                return done;
            });
            var counts = HistoricalCountAssertions.retained(rows, lo, hi, solver);
            if (counts != null) {
                sat++;
                if (!feasible) throw new AssertionError("False SAT " + rows);
            } else {
                unsat++;
                if (!solver.infeasible() || feasible) throw new AssertionError("Incorrect closure " + rows);
            }
            if (solver.certificate() != null) {
                if (HistoricalCountAssertions.replay(rows, lo, hi, solver.certificate(), 8_000_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("Invalid certificate " + rows + " " + budget.diagnostics());
                proofs++;
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Retained solver memory");
        work += budget.nodes();
    }

    private void lifecycle(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo,
                           BigInteger[] hi, PlanningBudget budget) {
        try (var solver = solver(rows, lo, hi, budget)) {
            CountFrontierChecks.finish(budget, 1024, solver::step);
            HistoricalCountAssertions.retained(rows, lo, hi, solver);
            if (solver.infeasible() && new Envelope(rows, lo, hi).feasible())
                throw new AssertionError("Limit produced a false closure");
        } catch (PlanningBudget.Exhausted | CancellationException expected) {
            // A resource interruption is inconclusive.
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Lifecycle memory leak");
    }

    private void run() {
        var r = new Random(51610303);
        for (int t = 0; t < 4000; t++) {
            int n = 2 + r.nextInt(4), m = 1 + r.nextInt(14);
            var lo = new BigInteger[n]; var hi = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = b(r.nextInt(5) - 2);
                hi[i] = lo[i].add(b(1 + r.nextInt(4)));
            }
            var rows = randomRows(r, n, m, 41, 20);
            var oracle = new Envelope(rows, lo, hi);
            sample(rows, lo, hi, oracle.feasible(), oracle);
        }
        // Pigeonhole contradictions with no dependence on propagation order.
        for (int holes = 3; holes <= 5; holes++) {
            int n = holes * (holes + 1);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int p = 0; p <= holes; p++) {
                var a = new long[n];
                for (int h = 0; h < holes; h++) a[p * holes + h] = -1;
                rows.add(row(-1, a));
            }
            for (int h = 0; h < holes; h++) for (int p = 0; p <= holes; p++)
                for (int q = p + 1; q <= holes; q++) {
                    var a = new long[n]; a[p * holes + h] = 1; a[q * holes + h] = 1;
                    rows.add(row(1, a));
                }
            var lo = new BigInteger[n]; var hi = new BigInteger[n];
            Arrays.fill(lo, b(0)); Arrays.fill(hi, b(1));
            sample(rows, lo, hi, false, null);
        }
        sample(List.of(row(-25, -3, -2), row(29, 5, 1)), new BigInteger[] {b(0), b(0)}, new BigInteger[2], true, null);
        for (int t = 0; t < 250; t++) {
            int n = 4;
            var lo = new BigInteger[n]; var hi = new BigInteger[n];
            Arrays.fill(lo, b(-2)); Arrays.fill(hi, b(3));
            var rows = randomRows(r, n, 8, 31, 15);
            for (int i = 0; i < n; i++) {
                var a = new long[n]; a[i] = 1; rows.add(row(3, a));
            }
            var oracle = new Envelope(rows, lo, hi);
            Arrays.fill(hi, null);
            Collections.shuffle(rows, r);
            sample(rows, lo, hi, oracle.feasible(), oracle);
        }
        var huge = b(1).shiftLeft(140);
        sample(List.of(new ExactLinearProgram.Constraint(Map.of(0, huge, 1, huge.negate()), huge.negate())),
                new BigInteger[] {huge, huge}, new BigInteger[] {huge.add(b(3)), huge.add(b(3))}, true, null);
        var rows = List.of(row(-4, -2, -3, -1), row(3, 1, 2, 3), row(0, -1, 1, 0));
        var lo = new BigInteger[] {b(0), b(0), b(0)}; var hi = new BigInteger[] {b(4), b(4), b(4)};
        for (int w = 1; w <= 300; w++) lifecycle(rows, lo, hi, new PlanningBudget(0, w, () -> false));
        for (int limit = 1; limit <= 500; limit++) {
            int stop = limit;
            var polls = new AtomicInteger();
            lifecycle(rows, lo, hi, new PlanningBudget(0, 1_000_000, 128L << 20,
                    () -> polls.incrementAndGet() > stop, System::nanoTime));
        }
        for (long mem : new long[] {1, 128, 1024, 4096, 8192, 12000, 16000, 32000, 65536})
            lifecycle(rows, lo, hi, new PlanningBudget(0, 1_000_000, mem, () -> false, System::nanoTime));
        if (systems != 4255 || checkedBoxes == 0 || pauses == 0) throw new AssertionError("Incomplete controls");
        System.out.println("locked=" + locked + " systems=" + systems + " SAT=" + sat + " UNSAT=" + unsat +
                " proofs=" + proofs + " turns=" + pauses + " checked root boxes=" + checkedBoxes + " work=" + work);
    }

    private static ArrayList<ExactLinearProgram.Constraint> randomRows(Random r, int n, int m, int range, int offset) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int j = 0; j < m; j++) {
            var a = new long[n];
            for (int i = 0; i < n; i++) a[i] = r.nextInt(11) - 5;
            rows.add(row(r.nextInt(range) - offset, a));
        }
        return rows;
    }
}
