// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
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
                Map.of(0, 1L, 1, 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var b = new PlanningBudget(0, 60_904, 16L << 20, () -> false, System::nanoTime);
        try (var s = new SeedOptimization<>(new GraphCompiler<>(rules), plan, stock, Map.of(), Set.of(), Set.of(), true, b)) {
            while (!s.step()) check(s.lowerBound() <= 2, "bad lower bound");
            var p = s.result();
            var proof = p.seedOptimality();
            check(p.feasible() && p.missingExact().isEmpty() && p.seeds().size() == 2, "incumbent");
            check(proof != null && proof.lowerTypeBound() == 2 && proof.cardinalityProven(), "missed bound");
            PlanVerifier.verify(p);
        }
        check(b.reservedBytes() == 0, "owner leak");
        b.closeMemory();
    }

    private static Field field(String name) throws ReflectiveOperationException {
        var f = SeedOptimization.class.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Method method(String name, Class<?>... parameters) throws ReflectiveOperationException {
        var m = SeedOptimization.class.getDeclaredMethod(name, parameters);
        m.setAccessible(true);
        return m;
    }

    private static BitSet row(List<Integer> choices, int... keys) {
        var bits = new BitSet();
        for (int key : keys) bits.set(choices.indexOf(key));
        return bits;
    }

    // Test pricing alone against a physical order. Only AB, BC, AC can
    // start. Each listed clause is independently checked with all omitted
    // loans enabled. The wide input stream need not arise in one search.
    @SuppressWarnings("unchecked")
    private static void clauses(int rotation, boolean wide) throws ReflectiveOperationException {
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
                first.inputs(), first.inputs(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var b = new PlanningBudget(0, 2_000_000, 8L << 20, () -> false, System::nanoTime);
        try (var s = new SeedOptimization<>(new GraphCompiler<>(rules), plan, stock, Map.of(), Set.of(), Set.of(), true, b)) {
            var phase = field("phase");
            while (phase.getInt(s) != 2) check(!s.step(), "missing support owner");
            var support = (SeedSupport<Integer>) field("support").get(s);
            var choices = (List<Integer>) field("choices").get(s);
            var add = method("addSupportCut", BitSet.class);
            var price = method("priceSupports");
            check(!support.verified(row(choices, 0, 3)), "incomplete support");
            field("selected").set(s, row(choices, 3));
            method("excludeSupport").invoke(s); // UNKNOWN cannot raise the lower bound.
            for (int i = 0; i < (wide ? 129 : 3); i++) {
                int a = wide ? 0 : i;
                var bits = row(choices, a, (a + 1) % 3, 3);
                if (wide) for (int k = 0; k < 8; k++)
                    if ((i & 1 << k) != 0) bits.set(choices.indexOf(k == 7 ? 69 : k + 4));
                check(support.verified(bits), "unproved wide row");
                add.invoke(s, bits);
                bits.clear();
            }
            while ((boolean) price.invoke(s)) {}
            check(s.lowerBound() == 1 && !s.cardinalityProven(), "exclusion promoted");
            for (int i = 0; i < 3; i++) {
                var bits = row(choices, i, (i + 1) % 3);
                check(support.verified(bits), "unproved pair");
                // Replacing a superset may keep the number of live rows unchanged.
                add.invoke(s, bits);
                add.invoke(s, bits);
                while ((boolean) price.invoke(s)) {}
                if (!wide) check(s.lowerBound() == 2, "stale equal-size replacement");
            }
            var proof = s.result().seedOptimality();
            check(proof != null && proof.cardinalityProven() && proof.lowerTypeBound() == 2 &&
                    !proof.quantitiesParetoProven() && !proof.fundedPreview(), "proof scope");
            PlanVerifier.verify(s.result());
        }
        check(b.reservedBytes() == 0, "pricing leak");
        b.closeMemory();
    }

    public static void main(String[] args) throws ReflectiveOperationException {
        owner();
        for (int r = 0; r < 3; r++) {
            clauses(r, false);
            clauses(r, true);
        }
        System.out.println("SeedSupportSubsumptionTest passed");
    }
}
