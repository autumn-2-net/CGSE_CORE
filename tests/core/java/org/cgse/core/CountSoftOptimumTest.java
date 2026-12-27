// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * Internal optimization only. The LP for the two soft rows has a unique,
 * integral minimum. Once its matching lower bound is handed to the owner,
 * the optimal count vector should be available too, before any fresh search.
 */
public final class CountSoftOptimumTest {
    static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE, H = BigInteger.valueOf(3);
    static void fractional(String mode) {
        // u >= (x+1)/2, v >= 1-x. The LP minimizes 4u+v at x=0,
        // u=1/2, v=1, value 3. The original integer x alone is not enough.
        // For integer selectors, x=0 has cost 5 and x=1 costs 4.
        var u = new CountSoftSearch.Soft(new ExactLinearProgram.Constraint(Map.of(0, O), O.negate()), BigInteger.valueOf(4));
        var v = new CountSoftSearch.Soft(new ExactLinearProgram.Constraint(Map.of(0, O.negate()), O.negate()), O);
        var b = new PlanningBudget(0, 2_000_000, 1_000_000, 0, 64L << 20, () -> false,
                System::nanoTime, !mode.endsWith("old"));
        try (var owner = new CountSoftSearch(List.of(), new BigInteger[]{Z}, new BigInteger[]{O},
                List.of(u, v), b, 65_536)) {
            while (!owner.step()) {}
            System.out.println(mode + " x=" + Arrays.toString(owner.counts()) + " cost=" + owner.cost() +
                    " optimal=" + owner.optimal() + " work=" + b.searchWork() + " " + b.diagnostics());
            if (!owner.optimal() || owner.infeasible() || !BigInteger.valueOf(4).equals(owner.cost()) ||
                    !Arrays.equals(owner.counts(), new BigInteger[]{O}))
                throw new AssertionError("LP has a fractional selector, no integral optimum");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
    static void run(String mode) {
        if (mode.startsWith("fraction")) { fractional(mode); return; }
        boolean one = mode.contains("one");
        var yes = one ? H : O;
        var no = one ? O : H;
        // Prefer x=1 (penalty yes if x=0) and x=0 (penalty no if x=1).
        var u = new CountSoftSearch.Soft(new ExactLinearProgram.Constraint(Map.of(0, O.negate()), O.negate()), yes);
        var v = new CountSoftSearch.Soft(new ExactLinearProgram.Constraint(Map.of(0, O), Z), no);
        var b = new PlanningBudget(0, 2_000_000, 1_000_000, 0, 64L << 20, () -> false,
                System::nanoTime, !mode.endsWith("old"));
        // Independent model. Selectors must satisfy u>=1-x and v>=x.
        // Exhausting x in {0,1} gives costs (yes, no). Over [0,1], the LP
        // cost is at least yes*(1-x)+no*x with strict nonzero slope.
        var expected = one ? O : Z;
        try (var owner = new CountSoftSearch(List.of(), new BigInteger[]{Z}, new BigInteger[]{O},
                List.of(u, v), b, 65_536)) {
            boolean done;
            BigInteger first = null;
            do {
                done = owner.step();
                if (first == null && owner.cost() != null) first = owner.cost();
                if (!mode.startsWith("plain") && O.equals(owner.lowerBound())) break;
            } while (!done);
            var got = owner.counts();
            System.out.println(mode + " firstCost=" + first + " lower=" + owner.lowerBound() +
                    " cost=" + owner.cost() + " x=" + Arrays.toString(got) + " optimal=" + owner.optimal() +
                    " done=" + done + " work=" + b.searchWork() + " " + b.diagnostics());
            if (!O.equals(owner.cost()) || !O.equals(owner.lowerBound()) || owner.infeasible() ||
                    !Arrays.equals(got, new BigInteger[]{expected}) || !owner.optimal())
                throw new AssertionError("exact integral LP optimum missed by optimizing soft search");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) args = "plainzero plainone zero one zeroold oneold fraction fractionold".split(" ");
        for (String mode : args) run(mode);
    }
}
