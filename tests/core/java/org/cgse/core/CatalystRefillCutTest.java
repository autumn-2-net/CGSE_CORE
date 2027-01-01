// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.LongSupplier;

/** The best physically admitted two-input purchase must survive every handoff deadline. */
public final class CatalystRefillCutTest {
    private static final class Clock implements LongSupplier {
        final List<GraphPlanningWork<String>> children = new ArrayList<>();
        final int cut;
        int checks;
        boolean stopped;
        Clock(int cut) { this.cut = cut; }
        @Override public long getAsLong() {
            if (!stopped && children.size() >= 2 && children.get(1).latest().plan() != null)
                stopped = ++checks == cut;
            return stopped ? 1_000_000_000L : 0;
        }
    }

    private static GraphRecipe<String> row(String name, long cost, boolean growth, boolean reverse) {
        var inputs = new ArrayList<GraphRecipe.Slot<String>>();
        if (growth) inputs.add(new GraphRecipe.Slot<>("C", 1));
        inputs.add(new GraphRecipe.Slot<>("Q", cost));
        inputs.add(new GraphRecipe.Slot<>("R", cost));
        if (reverse) Collections.reverse(inputs);
        return new GraphRecipe<>(name, name, inputs, Map.of("C", growth ? 2L : 1L));
    }

    private static long replay(GraphPlan<String> p, Map<String, Long> stock) {
        if (!p.target().equals("C") || p.status().executable() || p.amount() != (stock.isEmpty() ? 1 : 100) ||
                !p.missingExact().keySet().equals(Set.of("R", "Q")))
            throw new AssertionError("wrong order " + p.status() + " " + p.missingExact());
        var billed = new HashMap<String, BigInteger>();
        p.initialExact().forEach((k,q) -> {
            var shortage = q.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
            if (shortage.signum() > 0) billed.put(k, shortage);
        });
        if (!billed.equals(p.missingExact()) || !billed.get("Q").equals(billed.get("R")))
            throw new AssertionError("opening " + p.initialExact() + " vs " + p.missingExact());
        PlanVerifier.verify(p.fundedForVerification());
        return billed.get("Q").longValueExact();
    }

    private static int trial(boolean growth, boolean dearerFirst, boolean reverse, int cut) {
        var clock = new Clock(cut);
        var budget = new PlanningBudget(1000, 1_000_000, 1_000_000, 8192, 64L << 20, () -> false, clock);
        var shared = new GraphCompiler<>(List.of(row("grow", 1, true, reverse)));
        var stock = growth ? Map.of("C", 1L, "R", 80L, "Q", 80L) : Map.<String, Long>of();
        var owner = new CatalystPlanningWork<String>(new CatalystPolicy(16, 10), budget, policy -> {
            boolean dear = (policy.maxExtraCopies() > 0) == dearerFirst;
            var compiler = growth ? shared : new GraphCompiler<>(List.of(
                    row(dear ? "bulk" : "lean", dear ? 3 : 1, false, reverse == dear)));
            var g = new GraphPlanningWork<>(compiler, "C", growth ? 100 : 1, stock, true, true, budget).catalysts(policy);
            clock.children.add(g);
            return g;
        });
        try {
            while (!owner.step()) {}
            if (clock.children.size() < 2 || clock.stopped != (cut > 0))
                throw new AssertionError("handoff not observed " + clock.checks + "/" + cut);
            long first = replay(clock.children.get(0).latest().plan(), stock);
            long second = replay(clock.children.get(1).latest().plan(), stock);
            long picked = replay(owner.result(), stock);
            if (picked > Math.min(first, second) || cut == 0 && picked != (growth ? 20 : 1) ||
                    !owner.result().missingExact().equals(owner.latest().plan().missingExact()))
                throw new AssertionError("cut=" + cut + " growth=" + growth + " order=" + reverse
                        + " offered=" + first + "," + second + " charged=" + picked);
            return clock.checks;
        } finally {
            owner.close();
            if (budget.reservedBytes() != 0) throw new AssertionError("retained " + budget.reservedBytes());
        }
    }

    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) for (int mode = 0; mode < 3; mode++) {
            int checks = trial(mode == 2, mode == 0, reverse, 0);

            if (checks == 0) throw new AssertionError("untested handoff");
            for (int cut = 1; cut <= checks; cut++) trial(mode == 2, mode == 0, reverse, cut);
        }
    }
}
