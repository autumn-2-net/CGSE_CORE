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
        for (String mode : args.length == 0 ? new String[]{"soft", "hitting", "control", "partial"} : args)
            switch (mode) {
                case "soft" -> soft(2048);
                case "hitting" -> {
                    long boundary = hitting(100000, true, false);
                    hitting(boundary, false, true);
                }
                case "control" -> { soft(100000); hitting(100000, false, true); }
                case "partial" -> hitting(256, false, false);
                default -> throw new IllegalArgumentException(mode);
            }
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
    }

    private static void soft(long allowance) {
        // Fixed variables make the encoded model tiny, but checking the
        // original dense rows consumes enough to cross a local handoff.
        var b = budget();
        var fixed = new BigInteger[400];
        Arrays.fill(fixed, BigInteger.ZERO);
        var plus = new TreeMap<Integer, BigInteger>();
        var minus = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < fixed.length; i++) {
            plus.put(i, BigInteger.ONE);
            minus.put(i, BigInteger.ONE.negate());
        }
        var hard = List.of(new ExactLinearProgram.Constraint(plus, BigInteger.ZERO),
                new ExactLinearProgram.Constraint(minus, BigInteger.ZERO));
        var preference = new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ZERO);
        var soft = List.of(new CountSoftSearch.Soft(preference, BigInteger.ONE));
        try (var s = new CountSoftSearch(hard, fixed, fixed, soft, b, allowance)) {
            while (!s.step()) {}
            if (!Arrays.equals(s.counts(), fixed) || !BigInteger.ZERO.equals(s.cost()) ||
                    !s.cost().equals(s.lowerBound()) || !s.optimal() || s.infeasible())
                throw new AssertionError("The unique assignment costs zero. " + b.diagnostics());
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Soft memory leak");
    }

    private static long hitting(long allowance, boolean measure, boolean solved) {
        // Fourteen disjoint singleton cores force all selectors; the optimum is exactly fourteen.
        var b = new PlanningBudget(0, allowance, 64L << 20, () -> false, System::nanoTime);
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
