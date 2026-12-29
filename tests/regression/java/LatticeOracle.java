// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

import org.cgse.core.ExactLinearProgram.Constraint;

/** Replays both historical draw sequences. Interval offsets consume extra random draws. */
public final class LatticeOracle {
    public static void main(String[] args) {
        int equalities = run(false);
        int intervals = run(true);
        System.out.println("PASS 1500 lattice and 1500 interval models, 12000 attempts. Witnesses " +
                equalities + " and " + intervals);
    }

    private static int run(boolean intervals) {
        int found = 0;
        var random = new Random(262009);
        for (int test = 0; test < 1500; test++) {
            int n = 3 + random.nextInt(5);
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var planted = new BigInteger[n];
            var point = new ExactRational[n];
            for (int i = 0; i < n; i++) {
                low[i] = (test % 9 == 0 ? valueOf(Long.MAX_VALUE) : ZERO).add(valueOf(random.nextInt(3)));
                int width = 1 + random.nextInt(4);
                high[i] = low[i].add(valueOf(width));
                planted[i] = low[i].add(valueOf(random.nextInt(width + 1)));
                point[i] = new ExactRational(low[i].shiftLeft(1).add(valueOf(width)), TWO);
            }
            var rows = new ArrayList<Constraint>();
            for (int r = 0; r < 4; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    int v = random.nextInt(19) - 9;
                    if (v != 0) terms.put(i, valueOf(v));
                }
                var rhs = evaluate(terms, planted);
                if (r < 2 && intervals) {
                    var highLimit = rhs.add(valueOf(random.nextInt(6)));
                    pair(rows, terms, rhs.subtract(valueOf(random.nextInt(6))), highLimit);
                } else if (r < 2) pair(rows, terms, rhs, rhs);
                else rows.add(new Constraint(terms, rhs.add(valueOf(random.nextInt(5) - (test % 3 == 0 ? 3 : 0)))));
            }
            for (var face : CountLatticeStructure.Face.values()) {
                var budget = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
                try (var index = CountLatticeStructure.create(rows, budget);
                     var repair = new CountLatticeRepair(rows, low, high, point, face, budget, index)) {
                    while (!repair.step()) { }
                    var counts = repair.counts();
                    if (counts == null) continue;
                    for (int i = 0; i < n; i++)
                        if (counts[i].compareTo(low[i]) < 0 || counts[i].compareTo(high[i]) > 0)
                            throw new AssertionError("Bounds " + test);
                    if (!FiniteOracle.valid(rows, counts)) throw new AssertionError("Rows " + test);
                    found++;
                } finally {
                    if (budget.reservedBytes() != 0) throw new AssertionError("Retained face " + test);
                }
            }
        }
        return found;
    }

    private static void pair(List<Constraint> rows, Map<Integer, BigInteger> a, BigInteger low, BigInteger high) {
        rows.add(new Constraint(a, high));
        var opposite = new LinkedHashMap<Integer, BigInteger>();
        a.forEach((i, v) -> opposite.put(i, v.negate()));
        rows.add(new Constraint(opposite, low.negate()));
    }

    private static BigInteger evaluate(Map<Integer, BigInteger> terms, BigInteger[] values) {
        var sum = ZERO;
        for (var t : terms.entrySet()) sum = sum.add(values[t.getKey()].multiply(t.getValue()));
        return sum;
    }
}
