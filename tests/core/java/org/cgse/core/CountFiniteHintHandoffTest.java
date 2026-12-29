// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** A finite LP hint can supply a witness, never a negative conclusion or an exemption from scope. */
public final class CountFiniteHintHandoffTest {
    public static void main(String[] args) {
        var first = exactHint();
        solve(6, ONE, ZERO, false, null);
        // The relaxation contains this point, but an omitted constraint in
        // the full model excludes it. A second point remains available.
        solve(6, ONE, ZERO, false, first);

        // A one-unit shortfall can be invisible at the scale of the LP.
        // Both exactly satisfied and impossible equations have a numerical
        // solution. Check each answer against a separate bounded enumeration.
        int runs = 0;
        for (var scale : List.of(ONE, ONE.shiftLeft(90))) {
            for (int demand = 1; demand <= 49; demand++) {
                for (boolean equal : List.of(false, true)) {
                    solve(demand, scale, ZERO, equal, null);
                    solve(demand, scale, ONE, equal, null);
                    runs += 2;
                }
            }
        }
        System.out.println("Finite hint handoff, imported exclusion and " + runs + " exact boxes passed");
    }

    private static BigInteger[] exactHint() {
        var row = new ExactLinearProgram.Constraint(Map.of(0, valueOf(-2), 1, valueOf(-3)), valueOf(-6));
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, () -> 0);
        try (var session = new CountLpHint.Session();
             var result = session.start(List.of(row), new BigInteger[]{ZERO, ZERO}, new BigInteger[]{TEN, TEN}, budget)) {
            if (result == null || result.point == null) throw new AssertionError("No finite candidate");
            var point = new BigInteger[2];
            for (int i = 0; i < point.length; i++) {
                var value = result.point[i];
                if (!(value >= 0 && value <= 10 && Math.abs(value - Math.rint(value)) < 1e-8))
                    throw new AssertionError("Invalid rounded coordinate");
                point[i] = valueOf(Math.round(value));
            }
            if (point[0].multiply(TWO).add(point[1].multiply(valueOf(3))).compareTo(valueOf(6)) < 0)
                throw new AssertionError("Inexact candidate");
            return point;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked hint");
        }
    }

    private static void solve(int demand, BigInteger scale, BigInteger offset,
                                      boolean equal, BigInteger[] forbidden) {
        var t = scale.multiply(valueOf(demand)).add(offset);
        var a = scale.multiply(TWO);
        var b = scale.multiply(valueOf(3));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, a.negate(), 1, b.negate()), t.negate()));
        if (equal) rows.add(new ExactLinearProgram.Constraint(Map.of(0, a, 1, b), t));
        boolean exists = false;
        for (int x = 0; x <= 10; x++) for (int y = 0; y <= 10; y++) {
            if (forbidden != null && forbidden[0].intValueExact() == x && forbidden[1].intValueExact() == y) continue;
            int comparison = scale.multiply(valueOf(2L * x + 3L * y)).compareTo(t);
            if (equal ? comparison == 0 : comparison >= 0) exists = true;
        }
        var budget = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        budget.start();
        try (var search = new CountLcg(rows, new BigInteger[] {ZERO, ZERO}, new BigInteger[] {TEN, TEN}, budget)) {
            if (forbidden != null) {
                var guards = new ArrayList<ExactLinearProgram.Constraint>();
                for (int i = 0; i < 2; i++) {
                    guards.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), forbidden[i]));
                    guards.add(new ExactLinearProgram.Constraint(Map.of(i, ONE.negate()), forbidden[i].negate()));
                }
                if (!search.learn(new CountConflict(guards))) throw new AssertionError("Rejected scope");
            }
            while (!search.step()) {}
            var p = search.counts();
            if (exists != (p != null) || search.infeasible() == exists) throw new AssertionError("Oracle");
            if (p != null) {
                for (var n : p) if (n.signum() < 0 || n.compareTo(TEN) > 0) throw new AssertionError("Domain");
                if (Arrays.equals(p, forbidden)) throw new AssertionError("Imported exclusion");
                int cmp = a.multiply(p[0]).add(b.multiply(p[1])).compareTo(t);
                if (equal ? cmp != 0 : cmp < 0) throw new AssertionError("Original row");
            }
            long work = budget.searchWork();
            if (!search.step() || budget.searchWork() != work) throw new AssertionError("Repeated verification");
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Leaked memory");
        }
    }
}
