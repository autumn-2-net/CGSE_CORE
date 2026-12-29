// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/**
 * The selector compares vectors lexicographically, each vector with
 * componentwise <=. Incomparability stops comparison at the first distinct
 * vector. If x precedes y at i and y precedes z at j, equality holds through
 * min(i,j)-1 and x strictly precedes z at min(i,j). This remains true when
 * any step used only a strict preference among the first four coordinates.
 * A discarded nonwinner therefore cannot dominate an improving candidate.
 */
public final class CountPreferenceOrderTest {
    private record Sample(GraphPlan<String> plan, BigInteger executions, PlanPreference<String> price) {}

    private static Sample sample(int[] v) {
        // Distinct keys exercise unit-incomparability at each priority.
        // Return all borrowed inputs except the chosen net consumption.
        var initial = new LinkedHashMap<String, Long>();
        for (var key : List.of("D1", "D2", "S1", "S2", "C1", "C2")) initial.put(key, 1L);
        if (v[1] != 0) initial.put("R" + v[1], 1L);
        var outputs = new LinkedHashMap<>(initial);
        if (v[4] != 0) outputs.remove("C" + v[4]);
        if (v[5] != 0) outputs.put("P" + v[5], 1L);
        outputs.put("T", 1L);
        var inputs = initial.keySet().stream().map(k -> new GraphRecipe.Slot<>(k, 1)).toList();
        var recipe = new GraphRecipe<>("run", "run", inputs, outputs);
        var loop = new GraphRecipe<>("loop", "loop", List.of(new GraphRecipe.Slot<>("S1", 1)), Map.of("S1", 1L));
        var recipes = Map.of("run", recipe, "loop", loop);
        PlanStep word = new PlanStep.Batch("run", 1);
        BigInteger executions = BigInteger.ONE;
        if (v[3] != 0) {
            long many = 1L << 40;
            word = new PlanStep.Sequence(List.of(new PlanStep.Repeat(new PlanStep.Batch("loop", many), many), word));
            executions = executions.add(BigInteger.ONE.shiftLeft(80));
        }
        Map<String, Long> missing = v[0] == 0 ? Map.of() : Map.of("D" + v[0], 1L);
        Map<String, Long> seeds = v[2] == 0 ? Map.of() : Map.of("S" + v[2], 1L);
        var status = missing.isEmpty() ? GraphPlan.Result.FEASIBLE : GraphPlan.Result.MISSING_INPUT;
        var plan = new GraphPlan<>("T", 1, true, word, recipes, initial, seeds, missing, status, 0, 0);
        PlanVerifier.verify(plan.fundedForVerification());
        if (!executions.equals(plan.patternTimesExact().values().stream().reduce(BigInteger.ZERO, BigInteger::add)))
            throw new AssertionError("wrong physical count");
        return new Sample(plan, executions, PlanPreference.of(plan, SequenceSummary.of(word, recipes), executions));
    }

    // Zero is empty. 1 and 2 use distinct resource units except at the scalar run count.
    private static boolean lex(int[] x, int[] y, int width) {
        for (int i = 0; i < width; i++) if (x[i] != y[i])
            return i == 3 ? x[i] < y[i] : x[i] == 0;
        return false;
    }

    private static boolean pareto(int[] x, int[] y) {
        boolean strict = false;
        for (int i = 0; i < x.length; i++) if (x[i] != y[i]) {
            if (i == 3 ? x[i] > y[i] : x[i] != 0) return false;
            strict = true;
        }
        return strict;
    }

    public static void main(String[] ignored) {
        var coords = new ArrayList<int[]>();
        var prices = new ArrayList<Sample>();
        int n = 3 * 3 * 3 * 2 * 3 * 3;
        var better = new BitSet[n];
        var improvements = new BitSet[n];
        var dominance = new BitSet[n];
        for (int id = 0; id < n; id++) {
            int[] v = new int[6];
            int q = id;
            for (int j = 0; j < v.length; j++) {
                int base = j == 3 ? 2 : 3;
                v[j] = q % base;
                q /= base;
            }
            coords.add(v);
            prices.add(sample(v));
            better[id] = new BitSet(n);
            improvements[id] = new BitSet(n);
            dominance[id] = new BitSet(n);
        }
        for (int i = 0; i < n; i++) for (int j = 0; j < n; j++) {
            int[] x = coords.get(i), y = coords.get(j);
            var a = prices.get(i);
            var b = prices.get(j);
            boolean p = a.price().preferredTo(b.price()), d = pareto(x, y);
            if (p != lex(x, y, 6) || d && !p) throw new AssertionError("pair=" + i + "," + j);
            if (p) {
                better[i].set(j);
                improvements[j].set(i);
            }
            if (d) dominance[i].set(j);
            boolean prefix = PlanPreference.preferredPrefix(a.plan(), a.executions(), b.plan(), b.executions());
            if (prefix != lex(x, y, 4) || prefix && !p)
                throw new AssertionError("prefix disagreement at " + i + "," + j);
        }
        var scratch = new BitSet(n);
        for (int i = 0; i < n; i++) for (int j = 0; j < n; j++) {
            if (better[i].get(j)) {
                if (better[j].get(i)) throw new AssertionError("both directions");
                scratch.clear();
                scratch.or(better[j]);
                scratch.andNot(better[i]);
                if (!scratch.isEmpty()) throw new AssertionError("transitivity at " + i + "," + j);
            } else if (dominance[i].intersects(improvements[j])) {
                throw new AssertionError("nonwinner " + i + " can reject an improvement over " + j);
            }
        }
    }
}
