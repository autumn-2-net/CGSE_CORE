// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.cgse.core.CapturedRecipe.*;

/** Substitute tools must retain exact physical identity, including when a cached order used another tool. */
public final class NextFixedToolTest {
    private record Rule(String id, boolean fixed) implements StateFamily<String> {
        public boolean accepts(String key) { return key.startsWith(id + "/"); }
        public long capacity(String key) {
            return fixed ? Long.MAX_VALUE : Long.parseLong(key.substring(id.length() + 1));
        }
        public String nominalAfterOne(String key) {
            return fixed ? key : capacity(key) == 1 ? null : id + "/" + (capacity(key) - 1);
        }
        public Set<String> monotoneWearTerminals() { return Set.of(); }
    }

    private static Candidate<String> tool(String id, int life, boolean fixed) {
        var rule = new Rule(id, fixed);
        String key = id + "/" + life;
        return new Candidate<>(new Amount<>(key, 1), rule.nominalAfterOne(key), false, false, rule);
    }

    private static Input<String> item(String key) {
        return new Input<>(1, List.of(new Candidate<>(new Amount<>(key, 1), null, false)));
    }

    @SafeVarargs
    private static CapturedCatalog.Entry<String> recipe(String id, long amount, Input<String>... inputs) {
        return new CapturedCatalog.Entry<>(id, id, new CapturedRecipe<>(List.of(inputs),
                List.of(new Amount<>(id, amount)), false, false));
    }

    private static CapturedCatalog<String> catalog(boolean reverse, boolean twoTools, boolean wide) {
        var tools = new ArrayList<Candidate<String>>();
        tools.add(tool("iron", 256, false));
        if (wide) for (int i = 0; i < 93; i++) tools.add(tool("other" + i, 65535, false));
        tools.add(tool("iron", 246, false));
        tools.add(tool("fixed", 1, true));
        if (reverse) Collections.reverse(tools);
        var slot = new Input<>(1, tools, InputMode.MIXED);
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        entries.add(twoTools ? recipe("T", 1, slot, slot, item("cable")) : recipe("T", 1, slot, item("cable")));
        entries.add(recipe("cable", 1, item("wire")));
        entries.add(recipe("wire", 2, item("metal")));
        if (wide) for (int i = 0; i < 130; i++) entries.add(recipe("unused" + i, 1, item("other")));
        return new CapturedCatalog<>(entries);
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 650_000, 650_000, 8192, 128L << 20, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }

    private static void verify(CapturedCatalog<String> catalog, long amount, boolean fixed, boolean iron) throws Exception {
        var stock = new LinkedHashMap<>(Map.of("T", 10L, "wire", 29L, "metal", 136L, "iron/246", 1L));
        if (fixed) stock.put("fixed/1", 1L);
        for (int i = 0; i < 256; i++) stock.put("extra" + i, 1L);
        var budget = budget();
        var work = new RequestPlanningWork<>(null, catalog, "T", amount, stock, Set.of(), null, true, false,
                "REPORT_MISSING_ITEMS", new CatalystPolicy(4096, 1024), true, true, budget, () -> false,
                report -> { throw new AssertionError("Unexpected fallback " + report); });
        try (var scheduler = new PlanningScheduler(1, 2, 4096, 2_000_000)) {
            var plan = scheduler.submit(work, budget).get(20, TimeUnit.SECONDS);
            var initial = plan.initial();
            check(!work.fallbackMode() && plan.status().executable() && plan.amount() == amount, "Wrong result " + plan.status());
            check(initial.getOrDefault("fixed/1", 0L) == (fixed ? 1L : 0L) &&
                    initial.getOrDefault("iron/246", 0L) == (iron ? 1L : 0L), "Tool selection " + initial);
            var summary = SequenceSummary.of(plan.steps(), plan.recipes());
            check(summary.delta("T").equals(BigInteger.valueOf(amount)), "Stock substituted for fresh production");
            check(summary.delta("fixed/1").signum() == 0, "Lost physical tool");
            if (amount == 300) check(initial.get("metal") == 136L, "Incorrect upstream batches");
            PlanVerifier.verify(plan);
        } finally {
            work.close();
        }
        check(budget.reservedBytes() == 0, "Leaked tool planning memory");
    }

    private static void simultaneous() {
        var first = tool("fixed", 1, true);
        var second = tool("other", 1, true);
        var slot = new Input<>(1, List.of(tool("iron", 10, false), first, second));
        var catalog = new CapturedCatalog<>(List.of(recipe("T", 1, slot, slot)));
        var stock = Map.of("fixed/1", 1L, "other/1", 1L, "iron/10", 1L);
        var b = budget();
        try (var work = catalog.begin("T", 2, stock, Set.of(), Map.of(), true, true, b)) {
            while (!work.step()) {}
            var p = work.result().plan();
            check(p.status().executable() && p.initial().equals(Map.of("fixed/1", 1L, "other/1", 1L)),
                    "Competing slots need both fixed points: " + p.initial());
            PlanVerifier.verify(p);
        }
        check(b.reservedBytes() == 0, "Leaked simultaneous tool workspace");
    }

    private static void capacityIsNotIdentity() {
        StateFamily<String> changing = new StateFamily<>() {
            public String id() { return "charge"; }
            public boolean accepts(String key) { return key.startsWith("electric"); }
            public long capacity(String key) { return Long.MAX_VALUE; }
            public String nominalAfterOne(String key) { return "electric/discharged"; }
        };
        var charged = new Candidate<>(new Amount<>("electric/full", 1), "electric/discharged", false, false, changing);
        var slot = new Input<>(1, List.of(charged, tool("iron", 10, false)));
        var b = budget();
        try (var trial = new CapturedFixedTools<>(List.of(recipe("T", 1, slot)), Map.of("electric/full", 1L),
                Set.of(), b)) {
            while (!trial.step()) {}
            check(trial.result() == null, "Electric tool changed key despite unlimited nominal capacity");
        }
        check(b.reservedBytes() == 0, "Leaked decline workspace");
    }

    public static void main(String[] args) throws Exception {
        simultaneous();
        capacityIsNotIdentity();
        for (boolean reverse : List.of(false, true)) {
            var catalog = catalog(reverse, false, true);
            verify(catalog, 2, false, true);
            verify(catalog, 2, true, false);
            verify(catalog, 100, true, false);
            verify(catalog, 300, true, false);
            verify(catalog, 2, false, true);
            // A single returned object cannot occupy two simultaneous slots.
            // The original domain must still supply a second physical tool.
            verify(catalog(reverse, true, false), 1, true, true);
        }
        System.out.println("NextFixedToolTest PASS");
    }
}
