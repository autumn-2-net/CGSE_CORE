// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Exact checks for repeated affine substitution and sparse bound updates. */
public final class CountDemandReuseTest {
    private static int checks;
    private static long work;

    public static void main(String[] args) {
        for (int order = 0; order < 6; order++) {
            release(order);
            frontier(order);
        }
        System.out.println("CountDemandReuseTest checks=" + checks + " work=" + work);
    }

    private static ExactLinearProgram.Constraint row(long rhs, int... pairs) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < pairs.length; i += 2)
            terms.put(pairs[i], valueOf(pairs[i + 1]));
        return new ExactLinearProgram.Constraint(terms, valueOf(rhs));
    }

    private static void release(int order) {
        // At t=6 the simultaneous tight equations give a=-1/22.
        // The least integral point of the original block is (a,c)=(1,4).
        // Releasing a changes c, its leaf and a shared downstream sum;
        // the other blocks and their leaves are independent until released.
        int copies = 12, total = 3 * copies, t = total + 1;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var sum = new LinkedHashMap<Integer, BigInteger>();
        var witness = new BigInteger[t + 1];
        rows.add(row(-6, t, -1));
        witness[t] = valueOf(6);
        witness[total] = ZERO;
        sum.put(total, ONE.negate());
        for (int i = 0; i < copies; i++) {
            int a = 3 * i, c = a + 1, leaf = a + 2;
            rows.add(row(29, a, -5, c, 3, t, 3));
            rows.add(row(0, c, -5, a, 1, t, 3));
            rows.add(row(0, leaf, -1, a, 2, c, i + 1));
            sum.put(leaf, ONE);
            witness[a] = ONE;
            witness[c] = valueOf(4);
            witness[leaf] = valueOf(2 + 4L * (i + 1));
            witness[total] = witness[total].add(witness[leaf]);
        }
        rows.add(new ExactLinearProgram.Constraint(sum, ZERO));
        order(rows, order);
        verify(rows, witness);
        run(rows, witness.length, 2_000_000, 64L << 20, true);
        if (order == 0) {
            for (long allowance : new long[] {64, 3000, 9173, 20000})
                run(rows, witness.length, allowance, 64L << 20, false);
            for (long bytes : new long[] {512, 32_768, 72_000, 100_000, 128_000})
                run(rows, witness.length, 2_000_000, bytes, false);
        }
    }

    private static void frontier(int order) {
        // Repeated fan-in from staggered depths. Stock can absorb early
        // demand, later activations can still make it positive. A ceiling
        // on the shared supplier also propagates back through all branches.
        int last = 192;
        var witness = new BigInteger[last + 1];
        witness[0] = ONE.shiftLeft(137).add(valueOf(19));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), witness[0].negate()));
        var sum = new LinkedHashMap<Integer, BigInteger>();
        sum.put(last, valueOf(-5));
        BigInteger stock = ONE.shiftLeft(138);
        BigInteger demand = stock.negate();
        for (int i = 1; i < last; i++) {
            rows.add(row(0, i, -7, i - 1, 6));
            witness[i] = witness[i - 1].multiply(valueOf(6)).add(valueOf(6)).divide(valueOf(7));
            sum.put(i, ONE);
            demand = demand.add(witness[i]);
        }
        rows.add(new ExactLinearProgram.Constraint(sum, stock));
        witness[last] = demand.add(valueOf(4)).divide(valueOf(5));
        if ((order & 1) != 0) rows.add(new ExactLinearProgram.Constraint(Map.of(last, ONE), witness[last]));
        order(rows, order);
        verify(rows, witness);
        run(rows, witness.length, 1_000_000, 32L << 20, true);
    }

    private static void order(List<ExactLinearProgram.Constraint> rows, int order) {
        if (order == 1) Collections.reverse(rows);
        else if (order > 1) Collections.shuffle(rows, new Random(9824771L + order));
    }

    private static void run(List<ExactLinearProgram.Constraint> rows, int n, long allowance, long memory, boolean required) {
        var budget = new PlanningBudget(0, allowance, memory, () -> false, System::nanoTime);
        try (var projection = new CountDemandProjection(n, rows, budget, true)) {
            while (!projection.step()) {}
            var result = projection.result();
            if (result != null) verify(rows, result);
            else if (required) throw new AssertionError("No witness for " + n + " variables in " + projection.work());
            work += projection.work();
            checks++;
        } catch (PlanningBudget.Exhausted limit) {
            if (required || limit.limit() != PlanningBudget.Limit.SEARCH_LIMIT || budget.searchWork() <= allowance)
                throw limit;
            checks++;
        }
        if (budget.reservedBytes() != 0 || budget.peakBytes() > memory)
            throw new AssertionError("Projection memory mismatch");
    }

    private static void verify(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var x : point) if (x.signum() < 0) throw new AssertionError("Negative count");
        for (var row : rows) {
            var rest = row.upper();
            for (var e : row.terms().entrySet())
                rest = rest.subtract(e.getValue().multiply(point[e.getKey()]));
            if (rest.signum() < 0) throw new AssertionError("Violated original row " + row);
            checks++;
        }
    }
}
