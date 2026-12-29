// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;

/** FinalPolicyParity's 300,000 observations, checked by invariants instead of a retired policy copy. */
public final class HistoricalPortfolioTest {
    public static void main(String[] args) {
        for (int seed = 0; seed < 100; seed++) {
            var budget = new PlanningBudget(0, 1_000_000_000, () -> false);
            var a = new AnytimeQueue(budget);
            var b = new AnytimeQueue(budget);
            var x = new ArrayList<AnytimeQueue.Ticket>();
            var y = new ArrayList<AnytimeQueue.Ticket>();
            var random = new Random(seed);
            int n = 2 + random.nextInt(30);
            int[] visits = new int[n];
            for (int i = 0; i < n; i++) {
                long cost = random.nextInt(100000);
                x.add(a.add(i, cost, 0));
                y.add(b.add(i, cost, 0));
            }
            for (int t = 0; t < 3000; t++) {
                int disabled = t / 17 % n;
                for (int i = 0; i < n; i++) {
                    x.get(i).ready(i != disabled);
                    y.get(i).ready(i != disabled);
                }
                var p = a.select();
                var q = b.select();
                if (p == null || q == null || p.key().equals(disabled) || !p.key().equals(q.key()))
                    throw new AssertionError("Skipped eligibility or amplified progress");
                visits[(int) p.key()]++;
                int spent = t % 23 == 0 ? 1 : 1 + random.nextInt(10000);
                boolean gain = t < 1000 ? random.nextBoolean() : t >= 2000 && p.key().equals(0);
                boolean first = visit(budget, p, spent, gain ? 1 : 0);
                boolean scaled = visit(budget, q, spent, gain ? 7 : 0);
                if (first != scaled) throw new AssertionError("Scaled feedback changed deadline");
            }
            for (int i = 0; i < n; i++) {
                if (visits[i] == 0) throw new AssertionError("Starved an eligible frontier");
                x.get(i).finish();
                x.get(i).ready(true);
            }
            if (a.select() != null) throw new AssertionError("Retired portfolio reopened");
        }
        System.out.println("PASS historical scheduling 300000 decisions, intermittent eligibility, progress scaling");
    }

    private static boolean visit(PlanningBudget budget, AnytimeQueue.Ticket ticket, long spent, int repetitions) {
        try (var turn = ticket.begin()) {
            if (turn.yielded()) throw new AssertionError("Empty visit");
            budget.charge(spent);
            for (int i = 0; i < repetitions; i++) turn.progress();
            return turn.yielded();
        }
    }
}
