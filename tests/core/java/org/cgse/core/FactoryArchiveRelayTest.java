// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.math.BigInteger;

/** Each variant is independently executable when supplied. The archive must also have one physical ledger. */
public final class FactoryArchiveRelayTest {
    enum Kind { SAME, STOCK, BINDING, SMALLER, LARGER }
    static void check(boolean ok, String detail) { if (!ok) throw new AssertionError(detail); }

    static GraphRecipe<String> recipe(boolean pair, String key) {
        var a = new GraphRecipe.Slot<>(key, 1);
        var ports = pair ? List.of(a, new GraphRecipe.Slot<>("B", 1)) : List.of(a);
        return new GraphRecipe<>("make", "same-binding-name", ports, Map.of("G", 1L));
    }

    static boolean reconciles(GraphPlan<String> p, Map<String, Long> stock) {
        Map<String,BigInteger> expected = new HashMap<>();
        for (var e : p.initialExact().entrySet()) {
            var d = e.getValue().subtract(BigInteger.valueOf(stock.getOrDefault(e.getKey(), 0L)));
            if (d.signum() > 0) expected.put(e.getKey(), d);
        }
        return expected.equals(p.missingExact());
    }

    static void checkBundle(GraphPlan<String> p, Map<String, Long> a, Map<String, Long> b) {
        var bundle = new ArrayList<GraphPlan<String>>();
        bundle.add(p); bundle.addAll(p.alternatives());
        boolean paidA = true, paidB = true;
        var binding = p.recipes().get("make");
        for (var option : bundle) {
            PlanVerifier.verifyRuntimeInventory(option.feasible() ? option : option.fundedForVerification());
            check(option.target().equals("G") && option.amount() == p.amount(), "different order");
            paidA &= reconciles(option, a);
            paidB &= reconciles(option, b);
            var recipe = option.recipes().get("make");
            check(recipe != null && recipe.binding().equals(binding.binding()) &&
                    recipe.slots().equals(binding.slots()) && recipe.outputs().equals(binding.outputs()),
                    "one recipe ID names conflicting material contracts");
        }
        check(paidA || paidB, "no single inventory supports the displayed alternatives");
    }

    static void run(Kind kind, boolean next, boolean reverse) {
        long firstCount = kind == Kind.SMALLER ? 2 : 1;
        long secondCount = kind == Kind.LARGER ? 2 : 1;
        boolean pair = kind == Kind.STOCK || kind == Kind.SAME;
        var original = new GraphCompiler<>(List.of(recipe(pair, "A")));
        var replacement = kind == Kind.BINDING ? new GraphCompiler<>(List.of(recipe(false, "B"))) : original;
        var originalStock = pair ? Map.of(reverse ? "B" : "A", 1L) : Map.<String,Long>of();
        var changedStock = kind == Kind.STOCK ? Map.of(reverse ? "A" : "B", 1L) :
                kind == Kind.LARGER ? Map.of("A", 2L) : originalStock;
        var budget = new PlanningBudget(0, 1_000_000, 2_000_000, 8192, 64L << 20, () -> false, System::nanoTime, next);
        var children = new ArrayList<GraphPlanningWork<String>>();
        var work = new CatalystPlanningWork<String>(CatalystPolicy.STOCK, budget, policy -> {
            boolean first = children.isEmpty();
            var trial = new GraphPlanningWork<>(first ? original : replacement, "G", first ? firstCount : secondCount,
                    first ? originalStock : changedStock, false, true, budget).catalysts(policy);
            children.add(trial); return trial;
        });
        String label = kind + " next=" + next + " reverse=" + reverse;
        try {
            int n = 0;
            while (!work.step()) check(++n < 200_000, "stalled " + label);
            var result = work.result();
            var snap = work.latest();
            System.out.println(label + " count=" + result.amount() + " status=" + result.result() +
                    " main=" + result.missing() + " options=" + result.alternatives().stream().map(GraphPlan::missing).toList()
                    + " latest=" + (snap.plan() == null ? "none" : snap.plan().amount()) +
                    " originalInfeasible=" + snap.originalInfeasible());
            check(children.size() == 2, "did not reach the second trial");
            var one = children.get(0).result();
            check(reconciles(one, originalStock), "first child was not reconciled");
            PlanVerifier.verify(one.feasible() ? one : one.fundedForVerification());
            // Refusing an incompatible trial before running it is also a valid repair.
            if (result.amount() != firstCount)
                throw new AssertionError("a different quantity became the public result");
            checkBundle(result, originalStock, changedStock);
            check(snap.requestedAmount() == firstCount && snap.plan() != null &&
                    snap.plan().amount() == firstCount && PlanRetention.sameWitness(snap.plan(), result),
                    "owner and snapshot disagree");
            checkBundle(snap.plan(), originalStock, changedStock);
        } finally {
            work.close();
            check(budget.reservedBytes() == 0, "residual " + budget.reservedBytes());
        }
    }
    public static void main(String[] args) throws Exception {
        for (String config : List.of(
                "STOCK false false",
                "STOCK true true",
                "BINDING false false",
                "SAME false false",
                "SMALLER false false",
                "LARGER false false")) {
            attempt(config.split(" "));
        }
    }

    private static void attempt(String[] args) {
        run(Kind.valueOf(args[0]), Boolean.parseBoolean(args[1]), Boolean.parseBoolean(args[2]));
    }
}
