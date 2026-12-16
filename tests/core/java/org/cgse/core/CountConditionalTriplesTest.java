// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A third chosen literal may forbid a pair only below that branch. */
public final class CountConditionalTriplesTest {
    private record Model(BigInteger[] low, BigInteger[] high, List<ExactLinearProgram.Constraint> rows) {}

    public static void main(String[] args) {
        var random = new Random(9328471);
        int possible = 0, impossible = 0;
        for (int iteration = 0; iteration < 128; iteration++) {
            int n = 8 + random.nextInt(4);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            int sign = iteration % 2 == 0 ? 1 : -1;
            int goal = 3 + random.nextInt(n - 2);
            var model = box(n, rows);
            long all = (1L << n) - 1;
            add(model, all, -sign, sign > 0 ? -goal : n - goal, 0, 0);
            for (int j = 0; j < 2 * n; j++) {
                long triple = 0;
                while (Long.bitCount(triple) < 3) triple |= 1L << random.nextInt(n);
                add(model, triple, sign, sign > 0 ? 2 : -1, 0, 0);
            }
            // Extra weights or a second polarity can reject a relaxed
            // witness. Only the original rows decide whether it works.
            if (iteration % 3 == 0) add(model, 7, sign, sign > 0 ? 2 : 0, 3, -sign);
            if (iteration % 5 == 0) add(model, 3, sign, sign > 0 ? 1 : -1, 4, 3);
            if (iteration % 7 == 0) add(model, 7, -sign, sign > 0 ? -2 : 1, 0, 0);
            Collections.shuffle(rows, random);
            boolean expected = exhaustive(model, n);
            if (expected) possible++; else impossible++;
            check(search(model, 1024, 79) == expected, "incorrect result on " + iteration);
        }
        check(possible > 0 && impossible > 0, "missing polarity coverage");
        // Four disjoint blocks, capacity two per block, plus one free
        // auxiliary. The old full-row scan spent its slice before proving
        // the ten-literal demand impossible.
        var grouped = box(21, new ArrayList<>());
        add(grouped, (1L << 21) - 1, -1, -10, 0, 0);
        for (int offset = 0; offset < 20; offset += 5)
            for (int bits = 0; bits < 32; bits++) if (Integer.bitCount(bits) == 3)
                add(grouped, (long) bits << offset, 1, 2, 0, 0);
        check(!search(grouped, 1024, 113), "group upper bound");
        System.out.println("Conditional triples: " + possible + " feasible, " + impossible +
                " impossible by enumeration, grouped conflict verified");
    }

    private static Model box(int n, List<ExactLinearProgram.Constraint> rows) {
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = BigInteger.valueOf(i % 5 - 2);
            high[i] = low[i].add(BigInteger.ONE);
        }
        return new Model(low, high, rows);
    }

    // sum(sign * (x - lower)) + extra * (y - lower) <= limit
    private static void add(Model model, long set, int sign, int limit, int other, int extra) {
        var terms = new TreeMap<Integer, BigInteger>();
        for (long rest = set; rest != 0; rest &= rest - 1)
            terms.put(Long.numberOfTrailingZeros(rest), BigInteger.valueOf(sign));
        if (extra != 0) terms.put(other, BigInteger.valueOf(extra));
        var rhs = BigInteger.valueOf(limit);
        for (var term : terms.entrySet())
            rhs = rhs.add(term.getValue().multiply(model.low[term.getKey()]));
        model.rows.add(new ExactLinearProgram.Constraint(terms, rhs));
    }

    private static boolean exhaustive(Model model, int n) {
        var x = model.low.clone();
        for (int bits = 0; bits < 1 << n; bits++) {
            for (int i = 0; i < n; i++) x[i] = (bits & (1 << i)) == 0 ? model.low[i] : model.high[i];
            if (valid(model, x)) return true;
        }
        return false;
    }

    private static boolean valid(Model model, BigInteger[] x) {
        for (var row : model.rows) {
            var total = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) total = total.add(x[term.getKey()].multiply(term.getValue()));
            if (total.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static boolean search(Model model, long grant, long slice) {
        var budget = new PlanningBudget(0, 2_000_000, 2_000_000, 0, 8L << 20, () -> false, () -> 0L, true);
        try (var search = new CountCardinalitySearch(model.rows, model.low, model.high, budget, grant).retained()) {
            while (true) {
                while (!search.step()) {}
                if (!search.paused()) break;
                check(!search.infeasible() && search.counts() == null, "pause published a result");
                search.resume(slice);
            }
            if (search.infeasible()) return false;
            var x = search.counts();
            check(x != null && valid(model, x), "invalid or missing witness");
            for (int i = 0; i < x.length; i++)
                check(x[i].equals(model.low[i]) || x[i].equals(model.high[i]), "out of bounds");
            return true;
        } finally {
            check(budget.reservedBytes() == 0, "leaked search memory");
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
