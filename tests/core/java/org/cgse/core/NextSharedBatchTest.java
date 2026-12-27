// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static org.cgse.core.CapturedRecipe.*;

public final class NextSharedBatchTest {
    private static Input<String> exact(String key, long n) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, n), null, false)));
    }

    @SafeVarargs
    private static CapturedCatalog.Entry<String> pattern(String key, long n, Input<String>... inputs) {
        var recipe = new CapturedRecipe<>(List.of(inputs), List.of(new Amount<>(key, n)), false, false);
        return new CapturedCatalog.Entry<>(key, key, recipe);
    }

    private static void run(GraphMode mode, boolean reverse, int q, boolean shortOne) {
        var stock = new LinkedHashMap<String, Long>();
        var choices = new ArrayList<Candidate<String>>();
        for (int i = 0; i < 64; i++) {
            choices.add(new Candidate<>(new Amount<>("k" + i, q), null, false));
            long amount = i < (shortOne ? 17 : 18) ? q : q - 1;
            if (amount > 0) stock.put("k" + i, amount);
        }
        // The two branches share X, and one also spends k0. Eight X are
        // required, two from inventory and the rest in two runs of three.
        stock.put("X", 2L);
        stock.merge("k0", 2L, Long::sum);
        if (reverse) Collections.reverse(choices);
        var leaf = new CapturedRecipe<>(Collections.nCopies(9, new Input<>(1, choices)),
                List.of(new Amount<>("X", 3)), false, false);
        var entries = new ArrayList<>(List.of(
                pattern("T", 1, exact("U", 1), exact("V", 1)),
                pattern("U", 1, exact("X", 1), exact("k0", 1)),
                pattern("V", 1, exact("X", 3)),
                new CapturedCatalog.Entry<>("X", "X", leaf)));
        if (reverse) Collections.reverse(entries);
        var b = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20, () -> false, System::nanoTime, true);
        try (var w = new CapturedCatalog<>(entries).begin("T", 2, stock, false, true, b)
                .graphMode(mode).conditionalPreviews(true)) {
            while (!w.step()) {}
            var plan = w.result().plan();
            var produced = new HashMap<String, BigInteger>();
            plan.patternTimesExact().forEach((id, n) ->
                    produced.merge(plan.recipes().get(id).binding(), n, BigInteger::add));
            var need = PlanVerifier.initialExact(plan.steps(), plan.recipes(), "T", 2, plan.seeds());
            var gap = new HashMap<String, BigInteger>();
            need.forEach((k, n) -> {
                var d = n.subtract(BigInteger.valueOf(stock.getOrDefault(k, 0L)));
                if (d.signum() > 0) gap.put(k, d);
            });
            var twice = BigInteger.TWO;
            // Propagated prices pay for the two X in stock and
            // only count spendable q-sized lots on the other raw keys.
            boolean proven = shortOne && mode == GraphMode.FULL;
            if (plan.feasible() == shortOne || plan.conditionalPreview() != (shortOne && !proven) ||
                    !gap.equals(plan.missingExact()) || !need.equals(plan.initialExact()) ||
                    gap.size() != (shortOne ? 1 : 0) || shortOne && !gap.containsValue(BigInteger.ONE) ||
                    !produced.equals(Map.of("X", twice, "T", twice, "U", twice, "V", twice)) ||
                    w.coverage().domains().stream().anyMatch(d ->
                            d.expanded().compareTo(BigInteger.ONE) > 0 || d.additional().size() > 2))
                throw new AssertionError(plan.result() + " " + gap + " " + produced + " " + b.diagnostics());
            NextBindingSessionTest.evidence(w, mode, proven, proven);
            PlanVerifier.verifyRuntimeInventory(new GraphPlan<>("T", 2, false, plan.steps(), plan.recipes(),
                    need, plan.seeds(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0));
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("workspace leak");
        }
    }

    public static void main(String[] args) {
        for (var mode : GraphMode.values()) for (int q : new int[] {2, 1, 3})
            for (boolean reverse : List.of(false, true)) for (boolean shortOne : List.of(true, false))
                run(mode, reverse, q, shortOne);
        System.out.println("NextSharedBatchTest passed");
    }
}
