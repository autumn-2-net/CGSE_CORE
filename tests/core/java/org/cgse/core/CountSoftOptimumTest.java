// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import org.cgse.core.ExactLinearProgram.Constraint;

/** Reference objective values are computed in the original variables.
 * Check the production integer solver with and without the last unit. */
public final class CountSoftOptimumTest {
    record Penalty(Constraint row, BigInteger weight) {}

    static boolean valid(List<Constraint> rows, BigInteger[] point) {
        for (var row : rows) {
            BigInteger sum = ZERO;
            for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(point[e.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    static BigInteger score(List<Penalty> penalties, BigInteger[] point) {
        BigInteger cost = ZERO;
        for (var p : penalties) if (!valid(List.of(p.row()), point)) cost = cost.add(p.weight());
        return cost;
    }

    static void verify(List<Constraint> hard, List<Penalty> penalties, BigInteger[] lo, BigInteger[] hi, BigInteger optimum) {
        var rows = new ArrayList<>(hard);
        int n = lo.length, m = n + penalties.size();
        var low = Arrays.copyOf(lo, m);
        var high = Arrays.copyOf(hi, m);
        var price = new LinkedHashMap<Integer, BigInteger>();
        for (int j = n; j < m; j++) {
            var p = penalties.get(j - n);
            var terms = new LinkedHashMap<>(p.row().terms());
            var excess = p.row().upper().negate();
            for (var term : terms.entrySet()) {
                int i = term.getKey();
                var a = term.getValue();
                excess = excess.add(a.multiply(a.signum() > 0 ? hi[i] : lo[i]));
            }
            low[j] = ZERO;
            high[j] = ONE;
            price.put(j, p.weight());
            if (excess.signum() > 0) terms.put(j, excess.negate());
            rows.add(new Constraint(terms, p.row().upper()));
        }
        check(rows, low, high, optimum == null ? null : new Constraint(price, optimum), optimum, penalties);
        if (optimum != null) check(rows, low, high, new Constraint(price, optimum.subtract(ONE)), null, penalties);
    }

    private static void check(List<Constraint> input, BigInteger[] low, BigInteger[] high, Constraint cutoff,
                              BigInteger expected, List<Penalty> penalties) {
        var rows = new ArrayList<>(input);
        if (cutoff != null) rows.add(cutoff);
        var b = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
        try (var search = new CountDomainSearch(rows, low, high, b)) {
            while (!search.step()) {}
            b.cancel();
            var answer = search.counts();
            if (expected == null) {
                if (!search.infeasible() || answer != null) throw new AssertionError("cheaper assignment or incomplete proof");
            } else {
                if (answer == null || search.infeasible() || !valid(rows, answer) || !score(penalties, answer).equals(expected))
                    throw new AssertionError("weighted assignment " + Arrays.toString(answer) + " expected " + expected);
                for (int i = 0; i < answer.length; i++) if (answer[i].compareTo(low[i]) < 0 || answer[i].compareTo(high[i]) > 0)
                    throw new AssertionError("domain violation");
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("selector workspace");
        }
    }

    public static void main(String[] args) {
        var zero = new BigInteger[]{ZERO};
        var one = new BigInteger[]{ONE};
        var positive = new Constraint(Map.of(0, ONE.negate()), ONE.negate());
        var nonpositive = new Constraint(Map.of(0, ONE), ZERO);
        var harmless = new Penalty(new Constraint(Map.of(0, ONE), ONE), ONE);
        var preferences = new ArrayList<>(Collections.nCopies(8, harmless));
        verify(List.of(positive), preferences, zero, zero, null);
        verify(List.of(positive), preferences, zero, one, ZERO);
        preferences.set(0, new Penalty(positive, ONE));
        verify(List.of(), preferences, zero, zero, ONE);
        for (var yes : List.of(ONE, BigInteger.valueOf(3))) {
            var no = BigInteger.valueOf(4).subtract(yes);
            verify(List.of(), List.of(new Penalty(positive, yes), new Penalty(nonpositive, no)), zero, one, ONE);
        }
        // u >= (x+1)/2 and v >= 1-x. LP: x=0, u=1/2, v=1 costs 3.
        // Integer selectors must pay at least 4 even with integral x.
        var four = BigInteger.valueOf(4);
        verify(List.of(), List.of(new Penalty(new Constraint(Map.of(0, ONE), ONE.negate()), four),
                new Penalty(positive, ONE)), zero, one, four);
    }
}
