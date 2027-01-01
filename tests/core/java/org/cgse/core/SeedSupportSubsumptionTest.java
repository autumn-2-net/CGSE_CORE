// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Inclusion between verified seed requirements is independent of coverage,
 * cardinality trials and the transient column mapping used by pricing. */
public final class SeedSupportSubsumptionTest {
    private static void check(boolean test, String why) {
        if (!test) throw new AssertionError(why);
    }

    // No injected clauses. Each recipe can deliver once because its own raw
    // input is exhausted. The two types in this word are therefore optimal.
    private static void owner() {
        var rules = new ArrayList<GraphRecipe<Integer>>();
        var stock = new LinkedHashMap<Integer, Long>();
        for (int i = 0; i < 3; i++) {
            var out = new LinkedHashMap<Integer, Long>();
            out.put(i, 1L);
            out.put(-1, 1L);
            var rule = new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, 1),
                    new GraphRecipe.Slot<>(100 + i, 1)), out);
            stock.putAll(rule.inputs());
            rules.add(rule);
        }
        var used = Map.of("r0", rules.get(0), "r1", rules.get(1));
        var word = new PlanStep.Sequence(List.of(new PlanStep.Batch("r0", 1), new PlanStep.Batch("r1", 1)));
        var plan = new GraphPlan<>(-1, 2, true, word, used, Map.of(0, 1L, 1, 1L, 100, 1L, 101, 1L),
                Map.of(0, 1L, 1, 1L), Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(plan);
        var b = new PlanningBudget(0, 60_904, 16L << 20, () -> false, System::nanoTime);
        try (var s = new SeedOptimization<>(new GraphCompiler<>(rules), plan, stock, Map.of(), Set.of(), Set.of(), true, b)) {
            while (!s.step()) check(s.lowerBound() <= 2, "bad lower bound");
            var p = s.result();
            var proof = p.seedOptimality();
            check(p.status().executable() && p.missingExact().isEmpty() && p.seeds().size() == 2, "incumbent");
            check(proof != null && proof.lowerTypeBound() == 2 && proof.cardinalityProven(), "missed bound");
            PlanVerifier.verify(p);
        }
        check(b.reservedBytes() == 0, "owner leak");
        b.closeMemory();
    }

    private static BitSet row(List<Integer> choices, int... keys) {
        var bits = new BitSet();
        for (int key : keys) bits.set(choices.indexOf(key));
        return bits;
    }

    // A, B and C pairwise cooperate. Every recipe requires two different
    // startup loans. The other 67 keys cannot replace one of those loans.
    private static void clauses(int rotation, boolean wide) {
        var stock = new LinkedHashMap<Integer, Long>();
        for (int i = 0; i < 70; i++) stock.put(i, 1L);
        var rules = new ArrayList<GraphRecipe<Integer>>();
        for (int i = 0; i < 3; i++) {
            int j = (i + 1) % 3;
            var out = new LinkedHashMap<Integer, Long>();
            out.put(i, 1L);
            out.put(j, 1L);
            out.put(-1, 1L);
            if (i == 0) for (int v = 3; v < 70; v++) out.put(v, 1L);
            rules.add(new GraphRecipe<>("r" + i, "r" + i, List.of(new GraphRecipe.Slot<>(i, 1),
                    new GraphRecipe.Slot<>(j, 1)), out));
        }
        var first = rules.get(0);
        Collections.rotate(rules, rotation);
        var plan = new GraphPlan<>(-1, 1, true, new PlanStep.Batch(first.id(), 1), Map.of(first.id(), first),
                first.inputs(), first.inputs(), Map.of(), PlanningStatus.funded(), 0, 0);
        PlanVerifier.verify(plan);
        var b = new PlanningBudget(0, 2_000_000, 8L << 20, () -> false, System::nanoTime);
        var choices = new ArrayList<>(stock.keySet());
        Collections.rotate(choices, rotation);
        var loans = new HashMap<Integer, BigInteger>();
        for (int key : choices) loans.put(key, BigInteger.ONE);
        var support = new SeedSupport<>(rules, choices, Map.of(), loans, Set.of(), Set.of(), -1, 1, true, b);
        check(!support.verified(row(choices, 0, 3)), "incomplete support");
        var cuts = new ArrayList<BitSet>();
        for (int i = 0; i < (wide ? 129 : 3); i++) {
            int a = wide ? 0 : i;
            var bits = row(choices, a, (a + 1) % 3, 3);
            if (wide) for (int k = 0; k < 8; k++)
                if ((i & 1 << k) != 0) bits.set(choices.indexOf(k == 7 ? 69 : k + 4));
            check(support.verified(bits), "unproved wide row");
            cuts.add(bits);
        }
        price(cuts, choices, 1, b);
        for (int i = 0; i < 3; i++) {
            var bits = row(choices, i, (i + 1) % 3);
            check(support.verified(bits), "unproved pair");
            cuts.add(bits);
            cuts.add((BitSet) bits.clone());
        }
        price(cuts, choices, 2, b);
        // Feed the physical optimizer the original order alone. No inferred
        // clause, hypothetical selector or synthetic search state is injected.
        try (var search = new SeedOptimization<>(new GraphCompiler<>(rules), plan, stock,
                Map.of(), Set.of(), Set.of(), true, b)) {
            while (!search.step()) check(search.lowerBound() <= 2, "invalid bound");
            var proof = search.result().seedOptimality();
            check(proof != null && proof.cardinalityProven() && proof.lowerTypeBound() == 2 &&
                    !proof.fundedPreview(), "proof scope");
            PlanVerifier.verify(search.result());
        }
        check(b.reservedBytes() == 0, "pricing leak");
        b.closeMemory();
    }

    private static void price(List<BitSet> cuts, List<Integer> choices, int expected, PlanningBudget budget) {
        try (var search = CountHittingSet.unitCosts(cuts, choices.size(), budget)) {
            check(search != null, "projected support is representable");
            while (!search.step()) check(search.lowerBound().intValueExact() <= expected, "invalid price");
            check(search.optimal() && search.cost().intValueExact() == expected, "incorrect cover price");
            var selected = new BitSet();
            var values = search.counts();
            for (int i = 0; i < values.length; i++) if (values[i].signum() != 0) selected.set(i);
            check(selected.cardinality() == expected && cuts.stream().allMatch(selected::intersects),
                    "incorrect original coordinates");
        }
    }

    public static void main(String[] args) {
        owner();
        for (int r = 0; r < 3; r++) {
            clauses(r, false);
            clauses(r, true);
        }
        System.out.println("SeedSupportSubsumptionTest passed");
    }
}
