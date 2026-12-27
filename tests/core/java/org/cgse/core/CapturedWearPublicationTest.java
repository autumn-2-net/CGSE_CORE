// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** PRESERVE must not walk all future durability states of every substitute. */
public final class CapturedWearPublicationTest {
    private record Tool(String id, boolean fixed) implements StateFamily<String> {
        public boolean accepts(String key) { return key.startsWith(id); }
        public long capacity(String key) {
            return fixed ? Long.MAX_VALUE : Long.parseLong(key.substring(id.length()));
        }
        public String nominalAfterOne(String key) {
            long uses = capacity(key);
            return fixed ? key : uses > 1 ? id + (uses - 1) : null;
        }
        public Set<String> monotoneWearTerminals() { return Set.of(); }
    }

    public static void main(String[] args) throws Exception {
        for (boolean next : List.of(false, true)) {
            run(2, next, false, false);
            run(5, next, false, false);
            run(100, next, false, true);
            run(100, next, true, false);
        }
        closure();
        resume(false);
        resume(true);
        for (boolean reverse : List.of(false, true)) {
            preferEquivalentTools(reverse, CatalystPolicy.STOCK, false, true);
            preferEquivalentTools(reverse, CatalystPolicy.MINIMAL, false, true);
            preferEquivalentTools(reverse, CatalystPolicy.STOCK, true, true);
            preferEquivalentTools(reverse, CatalystPolicy.STOCK, false, false);
        }
        System.out.println("CapturedWearPublicationTest PASS");
    }

    private static void run(int count, boolean next, boolean fixed, boolean reverse) throws Exception {
        var choices = new ArrayList<CapturedRecipe.Candidate<String>>();
        for (int i = 0; i < 94; i++) {
            var family = new Tool("tool" + i + "/", i == 93);
            String key = family.id() + (i == 0 ? 256 : 1L << 31);
            choices.add(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1),
                    family.nominalAfterOne(key), false, false, family));
        }
        if (reverse) Collections.reverse(choices);
        boolean adjacent = count == 5;
        if (adjacent) {
            var rule = new Tool("tool0/", false);
            for (int uses : List.of(2, 3)) choices.add(new CapturedRecipe.Candidate<>(
                    new CapturedRecipe.Amount<>("tool0/" + uses, 1), "tool0/" + (uses - 1), false, false, rule));
        }
        var input = new CapturedRecipe.Input<>(1, choices, CapturedRecipe.InputMode.INDIVISIBLE);
        var material = new CapturedRecipe.Input<>(2, List.of(new CapturedRecipe.Candidate<>(
                new CapturedRecipe.Amount<>("part", 1), null, false)), CapturedRecipe.InputMode.INDIVISIBLE);
        var inputs = new ArrayList<>(List.of(material, input));
        if (adjacent) {
            var alternatives = new ArrayList<CapturedRecipe.Candidate<String>>();
            for (int i = 0; i < 24; i++) alternatives.add(new CapturedRecipe.Candidate<>(
                    new CapturedRecipe.Amount<>("part" + i, 1), null, false));
            inputs.add(new CapturedRecipe.Input<>(1, alternatives, CapturedRecipe.InputMode.INDIVISIBLE));
        }
        var recipe = new CapturedRecipe<>(inputs,
                List.of(new CapturedRecipe.Amount<>("machine", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)), true);
        String held = fixed ? "tool93/2147483648" : "tool0/246";
        var stock = adjacent ? Map.of("tool0/2", 1L, "tool0/3", 1L, "part", 10L, "part0", 5L) :
                Map.of(held, 1L, "part", 2L * count);
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20, () -> false, System::nanoTime, next);
        var request = new RequestPlanningWork<>(null, catalog, "machine", count, stock, Set.of(), null, true, false,
                "REPORT_MISSING_ITEMS", CatalystPolicy.MINIMAL, true, false, budget, () -> false, report -> {});
        try (var scheduler = new PlanningScheduler(1, 2, 1024, 2_000_000)) {
            var plan = scheduler.submit(request, budget).get(30, TimeUnit.SECONDS);
            if (!plan.feasible() || request.fallbackMode() || !plan.missingExact().isEmpty())
                throw new AssertionError("Lost verified wear proposal " + plan.result() + " " + budget.diagnostics());
            var replay = GraphFixtureRegression.summary(plan.steps(), plan.recipes(), new IdentityHashMap<>());
            for (String key : adjacent ? List.of("tool0/2", "tool0/3") : List.of(held)) {
                if (!BigInteger.ONE.equals(plan.initialExact().get(key)) || !BigInteger.ONE.equals(replay.need().get(key)))
                    throw new AssertionError("Wrong tool reservation " + replay);
            }
            if (adjacent && !BigInteger.valueOf(-5).equals(replay.delta().get("part0")) ||
                    !BigInteger.valueOf(count).equals(replay.delta().get("machine")) ||
                    !BigInteger.valueOf(-2L * count).equals(replay.delta().get("part")) ||
                    !fixed && !adjacent && !BigInteger.ONE.equals(replay.delta().get("tool0/" + (246 - count))))
                throw new AssertionError("Incorrect entity, wear or output " + replay);
        } finally {
            request.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked wear planning memory");
    }

    /** Two machines have returned after a restart. The remaining order needs
     * 998 uses of one real tool, regardless of the number of fuzzy alternatives. */
    private static void resume(boolean reverse) throws Exception {
        var choices = new ArrayList<CapturedRecipe.Candidate<String>>();
        for (int i = 0; i < 105; i++) {
            var rule = new Tool("w" + i + "/", false);
            String key = rule.id() + 8193;
            choices.add(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1),
                    rule.nominalAfterOne(key), false, false, rule));
        }
        if (reverse) Collections.reverse(choices);
        var inputs = new ArrayList<CapturedRecipe.Input<String>>();
        var held = new LinkedHashMap<String, Long>();
        for (int i = 0; i < 5; i++) {
            String part = "part" + i;
            inputs.add(new CapturedRecipe.Input<>(1, List.of(new CapturedRecipe.Candidate<>(
                    new CapturedRecipe.Amount<>(part, 1), null, false)), CapturedRecipe.InputMode.INDIVISIBLE));
            held.put(part, 998L);
        }
        inputs.add(new CapturedRecipe.Input<>(1, choices, CapturedRecipe.InputMode.INDIVISIBLE));
        held.put("machine", 2L);
        held.put("w0/8193", 1L);
        held.put("w0/8192", 1L);
        var checkpoint = new GraphJobRuntime.ReplanCheckpoint<>(1, "machine", 1000, Map.<String, Long>of(), held);
        var recipe = new CapturedRecipe<>(inputs, List.of(new CapturedRecipe.Amount<>("machine", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("make", "make", recipe)), true);
        var budget = new PlanningBudget(0, 60_000_000, 60_000_000, 8192, 128L << 20, () -> false, System::nanoTime, true);
        var request = new RequestPlanningWork<>(null, catalog, "machine", 1000, Map.of(), Set.of(), checkpoint,
                true, false, "REPORT_MISSING_ITEMS", CatalystPolicy.STOCK, true, false, budget, () -> false, report -> {});
        try (var scheduler = new PlanningScheduler(1, 2, 1024, 2_000_000)) {
            var plan = scheduler.submit(request, budget).get(45, TimeUnit.SECONDS);
            if (!plan.feasible() || request.fallbackMode() || !plan.missingExact().isEmpty())
                throw new AssertionError("Lost funded suffix " + plan.missingExact() + " " + budget.diagnostics());
            PlanVerifier.verify(plan);
            var replay = GraphFixtureRegression.summary(plan.steps(), plan.recipes(), new IdentityHashMap<>());
            if (!BigInteger.valueOf(998).equals(replay.delta().get("machine")) ||
                    !BigInteger.ONE.equals(plan.initialExact().getOrDefault("w0/8193", BigInteger.ZERO)
                            .add(plan.initialExact().getOrDefault("w0/8192", BigInteger.ZERO))))
                throw new AssertionError("Changed target or tool ownership " + plan.initialExact());
        } finally {
            request.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked state recovery workspace");
    }

    private static void preferEquivalentTools(boolean reverse, CatalystPolicy policy, boolean craftLess, boolean next) throws Exception {
        var stock = new LinkedHashMap<String, Long>();
        var candidates = new ArrayList<CapturedRecipe.Candidate<String>>();
        var order = new ArrayList<>(List.of("single/", "other/", "pair/"));
        if (reverse) Collections.reverse(order);
        for (String id : order) {
            var rule = new Tool(id, false);
            String key = id + 64;
            stock.put(key, id.equals("pair/") ? 2L : 1L);
            candidates.add(new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>(key, 1),
                    rule.nominalAfterOne(key), false, false, rule));
        }
        var input = new CapturedRecipe.Input<>(1, candidates, CapturedRecipe.InputMode.INDIVISIBLE);
        var recipe = new CapturedRecipe<>(List.of(input), List.of(new CapturedRecipe.Amount<>("unit", 1)), false, false);
        var catalog = new CapturedCatalog<>(List.of(new CapturedCatalog.Entry<>("run", "run", recipe)), true);
        var budget = new PlanningBudget(0, 40_000_000, 40_000_000, 8192, 128L << 20, () -> false, System::nanoTime, next);
        var request = new RequestPlanningWork<>(null, catalog, "unit", 40, stock, Set.of(), null, true, craftLess,
                craftLess ? "CRAFT_LESS" : "REPORT_MISSING_ITEMS", policy, true, false, budget, () -> false, report -> {});
        try (var scheduler = new PlanningScheduler(1, 2, 1024, 2_000_000)) {
            var plan = scheduler.submit(request, budget).get(30, TimeUnit.SECONDS);
            if (!plan.feasible() || plan.amount() != 40) throw new AssertionError("Lost the funded order");
            // Both values of the compatibility constructor select the same solver.
            if (!craftLess && policy.parallelism() > 1) {
                if (!plan.initialExact().equals(Map.of("pair/64", BigInteger.TWO)))
                    throw new AssertionError("Missed interchangeable stock " + plan.initialExact());
            } else if (plan.initialExact().size() != 1 || !plan.initialExact().containsValue(BigInteger.ONE)) {
                throw new AssertionError("Unrequested spare " + plan.initialExact());
            }
            PlanVerifier.verify(plan);
        } finally {
            request.close();
        }
    }

    private static void closure() {
        var budget = new PlanningBudget(0, 5000, () -> false);
        StateFamily<String> wear = new Tool("tool/", false);
        StateFamily<String> repair = new StateFamily<>() {
            public String id() { return wear.id(); }
            public boolean accepts(String state) { return state.equals("tool/1"); }
            public long capacity(String state) { return 1; }
            public String nominalAfterOne(String state) { return "tool/4"; }
        };
        var start = new CapturedRecipe.Candidate<>(new CapturedRecipe.Amount<>("tool/4", 1), "tool/3", false);
        var rules = new LinkedHashMap<StateFamily<String>, List<CapturedRecipe.Candidate<String>>>();
        rules.put(wear, List.of(start));
        rules.put(repair, List.of());
        try (var check = new CapturedStateReturnClosure<>(rules, budget)) {
            while (!check.step()) {}
            if (!check.complete() || !check.cycles().hasNext() || !check.returns("tool/4"))
                throw new AssertionError("Uncertified repair transition was skipped");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked closure memory");
    }
}
