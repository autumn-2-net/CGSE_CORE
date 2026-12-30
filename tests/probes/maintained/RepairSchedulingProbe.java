// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from RepairSchedulingProbe-e88ded872950. The original is archived in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

public final class RepairSchedulingProbe {
    record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi, ExactRational[] point) {
        CountNeighborhood repair(PlanningBudget budget) {
            return new CountNeighborhood(rows, lo, hi, point, budget);
        }

        boolean valid(BigInteger[] v) {
            if (v.length != lo.length) return false;
            for (int i = 0; i < v.length; i++)
                if (v[i].compareTo(lo[i]) < 0 || hi[i] != null && v[i].compareTo(hi[i]) > 0) return false;
            for (var row : rows) {
                BigInteger sum = BigInteger.ZERO;
                for (var e : row.terms().entrySet())
                    sum = sum.add(e.getValue().multiply(v[e.getKey()]));
                if (sum.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }

        void checkColoring(BigInteger[] v) {
            // There is one vertex more than colors. At least one pair must
            // share a color, which requires x=2 outside the LP fixing.
            if (!valid(v) || !BigInteger.TWO.equals(v[v.length - 1]))
                throw new AssertionError("Invalid clique repair " + Arrays.toString(v));
        }
    }

    private static BigInteger b(long v) { return BigInteger.valueOf(v); }

    static Model coloring(int colors, int order) {
        int vertices = colors + 1, n = vertices * colors + 1, x = n - 1;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        var p = new ExactRational[n];
        Arrays.fill(lo, b(0));
        Arrays.fill(hi, b(1));
        Arrays.fill(p, new ExactRational(b(1), b(colors)));
        hi[x] = b(2);
        p[x] = ExactRational.ZERO;
        for (int v = 0; v < vertices; v++) {
            var up = new LinkedHashMap<Integer, BigInteger>();
            var down = new LinkedHashMap<Integer, BigInteger>();
            for (int c = 0; c < colors; c++) {
                up.put(v * colors + c, b(1));
                down.put(v * colors + c, b(-1));
            }
            rows.add(new ExactLinearProgram.Constraint(up, b(1)));
            rows.add(new ExactLinearProgram.Constraint(down, b(-1)));
        }
        for (int v = 0; v < vertices; v++) for (int w = v + 1; w < vertices; w++) {
            for (int c = 0; c < colors; c++)
                rows.add(new ExactLinearProgram.Constraint(
                        Map.of(v * colors + c, b(2), w * colors + c, b(2), x, b(-1)), b(2)));
        }
        if (order > 0) Collections.shuffle(rows, new Random(918273L + order));
        return new Model(rows, lo, hi, p);
    }

    static boolean run(Model model, long quota, long bytes, long cancelAt) {
        var polls = new AtomicInteger();
        var budget = new PlanningBudget(0, quota, bytes,
                () -> cancelAt > 0 && polls.incrementAndGet() > cancelAt, System::nanoTime);
        try (var repair = model.repair(budget)) {
            while (!repair.step()) {}
            if (repair.counts() == null) return false;
            model.checkColoring(repair.counts());
            return true;
        } catch (CancellationException stop) {
            if (cancelAt <= 0 || polls.get() <= cancelAt) throw stop;
        } catch (PlanningBudget.Exhausted stop) {
            if (stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT &&
                    stop.limit() != PlanningBudget.Limit.MEMORY_LIMIT) throw stop;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Repair leak");
        }
        return false;
    }

    public static void main(String[] args) {
        int found = 0;
        for (int colors = 3; colors <= 8; colors++) for (int order = 0; order < 3; order++) {
            if (run(coloring(colors, order), 4_000_000, 64L << 20, 0)) found++;
        }
        if (found == 0) throw new AssertionError("No relaxed repairs");
        for (int stop = 1; stop <= 160; stop++) run(coloring(4, 0), 4_000_000, 64L << 20, stop);
        for (int bytes : new int[]{1, 1024, 8192, 32768, 65536}) run(coloring(4, 0), 4_000_000, bytes, 0);
        System.out.println("18 clique models, " + found + " repaired, 160 cancellation and 5 memory probes");
    }
}
