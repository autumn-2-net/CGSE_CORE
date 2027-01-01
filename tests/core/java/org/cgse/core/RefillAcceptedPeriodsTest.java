// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Rounded composite counts, accepted-incumbent ownership and interruption. */
public final class RefillAcceptedPeriodsTest {
    private static int checks;
    record Fixture(GraphPlan<String> plan, Map<String, Long> stock, long needed) {}

    static Fixture fixture(int length, int period, long goal, long seed, long joint, boolean reverse, boolean wrappers) {
        var base = RefillNormalizedWordTest.fixture(length / 2, 2, 1, goal, seed, joint, false, reverse, 3);
        var word = new ArrayList<PlanStep>();
        long rounds = period * ((Math.max(goal + seed, joint) + period - 1) / period + 2);
        for (int round = 0; round < rounds; round++) {
            int cut = 1 + round % period;
            for (int part = 0; part < 2; part++) {
                var segment = new ArrayList<PlanStep>();
                for (int i = part == 0 ? 0 : cut; i < (part == 0 ? cut : length); i++)
                    segment.add(new PlanStep.Batch("r" + i, 1));
                PlanStep atom = new PlanStep.Sequence(segment);
                if (wrappers) atom = new PlanStep.Sequence(List.of(new PlanStep.Repeat(atom, 1)));
                word.add(new PlanStep.Repeat(atom, 1));
            }
        }
        word.add(new PlanStep.Batch("finish", 1));
        var p = RefillWordPruningTest.literalPlan(new ArrayList<>(base.plan().recipes().values()),
                new PlanStep.Sequence(word), base.plan().seeds(), base.stock(), Set.of());
        return new Fixture(p, base.stock(), base.needed());
    }
    public static void main(String[] args) throws Exception {
        families(); contracts(); interruptions();
        System.out.println("RefillAcceptedPeriodsTest: assertions=" + checks);
    }
    private static void families() {
        int total = 0, atBound = 0;
        for (int length : new int[]{4, 8, 12}) for (int period : new int[]{2, 3, 4}) if (period < length)
        for (long goal : new long[]{1, period + 1}) for (long seed : new long[]{0, 2})
        for (long joint : new long[]{0, period + 2}) for (boolean reverse : List.of(false, true))
        for (boolean wrappers : List.of(false, true)) {
            var f = fixture(length, period, goal, seed, joint, reverse, wrappers);
            var b = budget(); GraphPlan<String> result;
            try (var owner = owner(f.plan, b)) {
                while (!owner.step()) {} long held = b.reservedBytes();
                result = reduce(f.plan, f.stock, Set.of(), true, false, b, owner.summary());
                check(b.reservedBytes() == held, "Released borrowed owner");
            }
            check(b.reservedBytes() == 0 && b.cachePreparationWork() == 0, "Private lease/account leak");
            total++;
            if (result.initialExact().get("feed").equals(BigInteger.valueOf(f.needed))) atBound++;
            // Each round costs one feed and grows A/joint by one. The final
            // order and restart reserve impose max(goal+max(seed,3),joint).
            check(result.initialExact().get("feed").equals(BigInteger.valueOf(f.needed)),
                    "Missed period bound " + length + "/" + period + "/" + goal + "/" + seed + "/" + joint + "/" + wrappers);
            check(result.initialExact().get("A").equals(BigInteger.valueOf(3)), "Startup seed changed");
            check(result.initialExact().get("tool").equals(BigInteger.ONE), "Lost returned tool");
            for (int i = 0; i < length; i++) check(result.patternTimesExact().get("r" + i).equals(BigInteger.valueOf(f.needed)), "Split required cycle");
        }
        System.out.println("Accepted periods: feed bound=" + atBound + "/" + total);
        check(total == 256 && atBound == total, "Period quality regressed");
    }
    private static void contracts() throws Exception {
        // Five required rounds round up to six in the period-2 incumbent;
        // the period pass must still improve it while retaining three A.
        var f = fixture(4, 2, 2, 2, 0, false, false);
        var original = f.plan; var b = budget();
        try (var owner = owner(original, b)) {
            while (!owner.step()) {}
            try (var work = new RefillWordPruning<>(original, f.stock, Set.of(), true, false, b, owner.summary())) {
                while (work.result() == original && !work.step()) {}
                verify(original, work.result(), f.stock, Set.of());
                check(work.result().initialExact().get("feed").compareTo(BigInteger.valueOf(6)) <= 0, "No first verified reduction");
                while (!work.step()) {}
                check(work.result().initialExact().get("feed").equals(BigInteger.valueOf(5)), "Follow-up did not improve accepted word");
                verify(original, work.result(), f.stock, Set.of());
            }
        }
        check(b.reservedBytes() == 0, "Accepted leases");
        var integral = fixture(4, 2, 1, 0, 0, false, false); b = budget();
        try (var owner = owner(integral.plan, b)) {
            while (!owner.step()) {}
            try (var work = new RefillWordPruning<>(integral.plan, integral.stock, Set.of(), true, false, b, owner.summary())) {
                while (!work.step()) {}
                check(work.result().initialExact().get("feed").equals(BigInteger.valueOf(4)), "Integral supply bound");
            }
        }
        check(b.reservedBytes() == 0, "Integral leases");

        original = RefillWordPruningTest.literalPlan(new ArrayList<>(f.plan.recipes().values()), f.plan.steps(), f.plan.seeds(), f.stock, Set.of("feed"));
        b = budget(); var result = reduce(original, f.stock, Set.of("feed"), true, false, b, null);
        check(!result.missingExact().containsKey("feed") && result.initialExact().get("feed").equals(BigInteger.valueOf(5)), "External follow-up supply");
        check(b.reservedBytes() == 0, "External leases");

        original = new GraphPlan<>(f.plan.target(), f.plan.amount(), f.plan.preserveSeeds(), f.plan.steps(), f.plan.recipes(),
                f.plan.initialExact(), f.plan.seeds(), f.plan.missingExact(), PlanningStatus.refill(false).in(PlanningStatus.Model.INCOMPLETE), 0, 0);
        b = budget(); result = reduce(original, f.stock, Set.of(), true, false, b, null);
        check(result.status().model() == PlanningStatus.Model.INCOMPLETE && result.initialExact().get("feed").equals(BigInteger.valueOf(5)), "Promoted incomplete coverage");
        check(b.reservedBytes() == 0, "Incomplete leases");

        var recipes = new ArrayList<>(f.plan.recipes().values());
        var last = recipes.get(3); var outputs = new LinkedHashMap<>(last.outputs()); outputs.put("G", 1L);
        recipes.set(3, new GraphRecipe<>(last.id(), last.binding(), last.slots(), outputs));
        original = RefillWordPruningTest.literalPlan(recipes, f.plan.steps(), f.plan.seeds(), f.stock, Set.of());
        b = budget(); result = reduce(original, f.stock, Set.of(), true, false, b, null);
        check(result.patternTimesExact().equals(original.patternTimesExact()), "Lost forced target surplus");
        check(b.reservedBytes() == 0, "Forced credit leases");
        b = budget(); result = reduce(original, f.stock, Set.of(), false, false, b, null);
        // The loop itself supplies G, so ordinary mode can omit finish while
        // retaining A=4 after one round (above the restart reserve of three).
        check(result.initialExact().get("feed").equals(BigInteger.ONE), "Kept unrequested surplus");
        check(b.reservedBytes() == 0, "Ordinary credit leases");

        recipes = new ArrayList<>(f.plan.recipes().values());
        var first = recipes.get(0); var slots = new ArrayList<>(first.slots()); slots.add(new GraphRecipe.Slot<>("configuration", 1L, 0, true));
        recipes.set(0, new GraphRecipe<>(first.id(), first.binding(), slots, first.outputs()));
        original = RefillWordPruningTest.literalPlan(recipes, f.plan.steps(), f.plan.seeds(), f.stock, Set.of()); b = budget();
        check(reduce(original, f.stock, Set.of(), true, false, b, null) == original, "Changed configuration dispatch");
        check(b.reservedBytes() == 0, "Configuration leases");
    }
    private static void interruptions() throws Exception {
        var f = fixture(4, 2, 2, 2, 0, false, false);
        RefillWordPruningTest.lifecycle(f.plan, f.stock);
    }
    private static GraphPlan<String> reduce(GraphPlan<String> p, Map<String, Long> stock, Set<String> external, boolean force,
                                           boolean ignore, PlanningBudget b, SequenceSummary<String> known) {
        GraphPlan<String> result;
        try (var work = new RefillWordPruning<>(p, stock, external, force, ignore, b, known)) { while (!work.step()) {} result = work.result(); }
        verify(p, result, stock, external); return result;
    }
    private static void verify(GraphPlan<String> original, GraphPlan<String> result, Map<String, Long> stock, Set<String> external) {
        RefillWordPruningTest.literalVerify(result, stock, external);
        result.initialExact().forEach((k, n) -> check(n.compareTo(original.initialExact().getOrDefault(k, BigInteger.ZERO)) <= 0, "Increased withdrawal"));
        result.missingExact().forEach((k, n) -> check(n.compareTo(original.missingExact().getOrDefault(k, BigInteger.ZERO)) <= 0, "Increased shortage"));
        check(result.recipes().equals(original.recipes()) && result.seeds().equals(original.seeds()), "Changed binding/seeds");
    }
    private static PlanVerification<String> owner(GraphPlan<String> p, PlanningBudget b) {
        return PlanVerification.refill(GraphPlan.ownedRefill(p, p.steps(), p.recipes(), p.initialExact(), Map.of(), PlanningStatus.funded(), 0), b);
    }
    private static PlanningBudget budget() { return MissingMaterialExpansionTest.budget(100000); }
    private static void check(boolean condition, String why) { checks++; if (!condition) throw new AssertionError(why); }
}
