// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.List;
import java.util.TreeMap;
import java.util.Map;

/** The final admissible step may already have closed the objective gap. */
public final class CountOptimumStopTest {
    public static void main(String[] args) {
        long paid = dense(2_000_000);
        dense(paid);
        long boundary = hitting(100_000, true, false);
        hitting(boundary, false, true);
        hitting(boundary - 1, false, false);
    }

    private static long dense(long limit) {
        var b = new PlanningBudget(0, limit, 64L << 20, () -> false, System::nanoTime);
        var fixed = new BigInteger[400];
        Arrays.fill(fixed, BigInteger.ZERO);
        var plus = new TreeMap<Integer, BigInteger>();
        var minus = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < fixed.length; i++) {
            plus.put(i, BigInteger.ONE);
            minus.put(i, BigInteger.ONE.negate());
        }
        var rows = List.of(new ExactLinearProgram.Constraint(plus, BigInteger.ZERO),
                new ExactLinearProgram.Constraint(minus, BigInteger.ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO));
        try (var s = new CountDomainSearch(rows, fixed, fixed, b)) {
            while (!s.step()) {}
            if (!Arrays.equals(s.counts(), fixed) || s.infeasible())
                throw new AssertionError("Lost unique assignment");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Dense witness leak");
        return b.nodes();
    }

    private static long hitting(long limit, boolean measure, boolean solved) {
        // Fourteen disjoint singleton cores force all selectors; the optimum is exactly fourteen.
        var b = new PlanningBudget(0, limit, 64L << 20, () -> false, System::nanoTime);
        var weights = new BigInteger[14];
        Arrays.fill(weights, BigInteger.ONE);
        var cores = new ArrayList<BitSet>();
        for (int i = 0; i < weights.length; i++) {
            var core = new BitSet();
            core.set(i);
            cores.add(core);
        }
        try (var s = new CountHittingSet(cores, weights, b)) {
            try {
                while (!s.step()) if (measure && s.lowerBound().equals(s.cost())) break;
            } catch (PlanningBudget.Exhausted stop) {
                if (solved || measure || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
            }
            boolean equal = s.lowerBound().equals(s.cost());
            if (s.infeasible() || !Arrays.equals(s.counts(), weights) ||
                    !BigInteger.valueOf(14).equals(s.cost()) ||
                    equal != (measure || solved) || !measure && s.optimal() != solved)
                throw new AssertionError("Hitting-set gap and status disagree. " + b.diagnostics());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Hitting-set memory leak");
        return b.searchWork();
    }
}
