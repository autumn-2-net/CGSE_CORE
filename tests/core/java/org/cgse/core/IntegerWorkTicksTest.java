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
        var cost = CountLcg.class.getDeclaredField("workTicks");
        cost.setAccessible(true);
        var lo = new BigInteger[size];
        var hi = new BigInteger[size];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, size == 2 ? ONE : BigInteger.TEN);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < size - 1; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
        try (var solver = new CountLcg(rows, lo, hi, b, 4096)) {
            long paid = b.threadSearchTicks() - start;
            record Visit(boolean done, long ticks) {}
            Callable<Visit> step = () -> {
                long mark = b.threadSearchTicks();
                return new Visit(solver.step(), b.threadSearchTicks() - mark);
            };
            for (int i = 0; i < 200; i++) {
                var visit = i % 2 == 0 ? step.call() : worker.submit(step).get(5, TimeUnit.SECONDS);
                paid += visit.ticks();
                long actual = cost.getLong(solver), expected = paid;
                if (actual != expected)
                    throw new AssertionError("visit " + i + " offset " + offset + " ticks " + actual + " actual " + expected);
                if (visit.done()) return;
                b.operation(PlanningBudget.Operation.SCAN, 0);
            }
            throw new AssertionError("stalled");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked workspace");
        }
    }

    private static void repair(int offset, long allowance) {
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
        // 130 to copy, 1.5 for both bounds. The next visit sees 132 work.
        int released = CountRepairDomains.widen(List.of(row), low, high, lo, hi, fixed, b, allowance);
        boolean opened = allowance > 132;
        if (released != (opened ? 1 : 0) || opened == fixed.get(1) || !lo[1].equals(opened ? ZERO : ONE))
            throw new AssertionError("grant " + allowance + ", offset " + offset + ", released " + released);
        if (b.reservedBytes() != 0) throw new AssertionError("leaked repair");
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (String mode : args.length == 0 ? new String[]{"small", "finite", "block", "allow"} : args)
                for (int offset = 0; offset < 4; offset++) {
                    switch (mode) {
                        case "small" -> search(offset, worker, 2);
                        case "finite" -> search(offset, worker, 35);
                        case "block" -> repair(offset, 132);
                        case "allow" -> repair(offset, 133);
                        default -> throw new IllegalArgumentException(mode);
                    }
                }
        } finally { worker.shutdownNow(); }
    }
}
