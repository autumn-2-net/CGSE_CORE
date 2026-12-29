// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;
import static java.math.BigInteger.*;

/** Previously used worker fractions must not round a nested visit up or down. */
public final class IntegerWorkTicksTest {
    private static PlanningBudget start(int offset) {
        var b = new PlanningBudget(0, 65536, 65536, 8192, 64L << 20, () -> false, System::nanoTime, true);
        b.threadWork();
        for (int i = 0; i < offset; i++) b.operation(PlanningBudget.Operation.SCAN, 0);
        return b;
    }

    private static void search(int offset, ExecutorService worker, int size) throws Exception {
        var b = start(offset);
        long start = b.threadSearchTicks();
        long other = b.searchTicks();
        var lo = new BigInteger[size];
        var hi = new BigInteger[size];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, size == 2 ? ONE : BigInteger.TEN);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < size - 1; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
        try (var solver = new CountLcg(rows, lo, hi, b)) {
            long paid = b.threadSearchTicks() - start;
            record Visit(boolean done, long ticks) {}
            Callable<Visit> step = () -> {
                long mark = b.threadSearchTicks();
                return new Visit(solver.step(), b.threadSearchTicks() - mark);
            };
            for (int i = 0; i < 200; i++) {
                var visit = i % 2 == 0 ? step.call() : worker.submit(step).get(5, TimeUnit.SECONDS);
                paid += visit.ticks();
                long actual = b.searchTicks() - other, expected = paid;
                if (actual != expected)
                    throw new AssertionError("visit " + i + " offset " + offset + " ticks " + actual + " actual " + expected);
                if (visit.done()) return;
                other += b.operation(PlanningBudget.Operation.SCAN, 0);
            }
            throw new AssertionError("stalled");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked workspace");
        }
    }

    private static long repair(int offset, boolean transfer, ExecutorService worker) throws Exception {
        var b = start(offset);
        int n = 65;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        var lo = low.clone();
        lo[0] = lo[1] = ONE;
        var hi = lo.clone();
        var fixed = new BitSet();
        fixed.set(1, n);
        var terms = new LinkedHashMap<Integer, BigInteger>();
        terms.put(0, ONE);
        terms.put(1, ONE);
        var row = new ExactLinearProgram.Constraint(terms, ONE);
        long before = b.searchTicks();
        try (var probe = new CountRepairDomains(List.of(row), low, high, lo, hi, fixed, b)) {
            if (probe.step() || !fixed.get(1) || !lo[1].equals(ONE))
                throw new AssertionError("Probe changed a bound before inspecting a row");
            boolean finished = transfer ? worker.submit(probe::step).get(5, TimeUnit.SECONDS) : probe.step();
            while (!finished) finished = probe.step();
            if (fixed.get(1) || !lo[1].equals(ZERO) || !hi[1].equals(ONE) || fixed.cardinality() != n - 2)
                throw new AssertionError("Repair escaped the necessary release");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked repair");
        return b.searchTicks() - before;
    }

    private static void implicationPaths() {
        // Each pass reaches just one more predecessor. A distant fixing must
        // remain discoverable even in this order.
        int n = 44;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE), ZERO));
        for (int i = 0; i + 1 < n; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate(), i + 1, ONE), ZERO));
        var fixed = new BitSet();
        fixed.set(n - 1);
        var lower = lo.clone();
        lower[n - 1] = ONE;
        var b = start(0);
        try (var probe = new CountRepairDomains(rows, lo, hi, lower, hi.clone(), fixed, b)) {
            while (!probe.step()) {}
            if (!fixed.isEmpty() || !Arrays.equals(lower, lo)) throw new AssertionError("Lost transitive cause");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked transitive reasons");

        // x >= y + 1, y >= x. The unrelated z fixing must survive. An
        // unbounded or extremely wide speculative cycle cannot consume the
        // parent search or export a contradiction.
        for (var max : new BigInteger[]{null, ONE.shiftLeft(80)}) {
            var budget = new PlanningBudget(0, 1024, 1L << 20, () -> false, System::nanoTime);
            var a = new BigInteger[]{ZERO, ZERO, ZERO};
            var h = new BigInteger[]{max, max, ONE};
            var test = a.clone();
            test[2] = ONE;
            fixed.set(2);
            var cycle = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE), ONE.negate()),
                    new ExactLinearProgram.Constraint(Map.of(1, ONE.negate(), 0, ONE), ZERO));
            try (var probe = new CountRepairDomains(cycle, a, h, test, h.clone(), fixed, budget)) {
                while (!probe.step()) {}
                if (!fixed.get(2) || !Arrays.equals(test, new BigInteger[]{ZERO, ZERO, ONE}) ||
                        !Arrays.equals(probe.upper, h)) throw new AssertionError("Probe domain leaked");
            }
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked cyclic reasons");
        }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            implicationPaths();
            long reference = repair(0, false, worker);
            for (int offset = 0; offset < 4; offset++) {
                search(offset, worker, 2);
                search(offset, worker, 35);
                if (repair(offset, true, worker) != reference)
                    throw new AssertionError("Worker changes or scan fractions changed repair charges");
            }
        } finally { worker.shutdownNow(); }
    }
}
