// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.*;
import java.util.concurrent.TimeUnit;

import static org.cgse.core.CapturedRecipe.*;

/** A finite projection can price operations as tools. Publish the verified physical shortfall. */
public final class NextWearRefillTest {
    private static final String NEW = "iron/256", WORN = "iron/246";
    private record Wear(String id) implements StateFamily<String> {
        public boolean accepts(String key) { return key.startsWith(id + "/"); }
        public long capacity(String key) { return Long.parseLong(key.substring(id.length() + 1)); }
        public String nominalAfterOne(String key) {
            return capacity(key) == 1 ? null : id + "/" + (capacity(key) - 1);
        }
        public Set<String> monotoneWearTerminals() { return Set.of(); }
    }

    private static Candidate<String> tool(String key) {
        var rule = new Wear(key.substring(0, key.indexOf('/')));
        return new Candidate<>(new Amount<>(key, 1), rule.nominalAfterOne(key), false, false, rule);
    }

    private static CapturedCatalog<String> catalog(boolean reverse, boolean twoSlots, boolean wide) {
        return catalog(reverse, twoSlots, wide, 0);
    }

    private static CapturedCatalog<String> catalog(boolean reverse, boolean twoSlots, boolean wide, int unrelated) {
        var tools = new ArrayList<Candidate<String>>();
        tools.add(tool(NEW));
        if (wide) for (int i = 0; i < 93; i++) tools.add(tool("other" + i + "/65535"));
        tools.add(tool(WORN));
        if (reverse) Collections.reverse(tools);
        var slot = new Input<>(1, tools, InputMode.MIXED);
        var hull = new Input<>(1, List.of(new Candidate<>(new Amount<>("hull", 1), null, false)));
        var recipe = new CapturedRecipe<>(twoSlots ? List.of(slot, slot, hull) : List.of(slot, hull),
                List.of(new Amount<>("T", 1)), false, false);
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        entries.add(new CapturedCatalog.Entry<>("T", "T", recipe));
        for (int i = 0; i < unrelated; i++) {
            var raw = new Input<>(1, List.of(new Candidate<>(new Amount<>("raw" + i, 1), null, false)));
            String id = "other" + i;
            entries.add(new CapturedCatalog.Entry<>(id, id,
                    new CapturedRecipe<>(List.of(raw), List.of(new Amount<>(id, 1)), true, false)));
        }
        return new CapturedCatalog<>(entries);
    }

    private static void verify(CapturedCatalog<String> catalog, long count, Map<String, Long> stock,
                               Map<String, Long> missing) throws Exception {
        verify(catalog, count, stock, missing, 4_000_000);
    }

    private static void verify(CapturedCatalog<String> catalog, long count, Map<String, Long> stock,
                               Map<String, Long> missing, long work) throws Exception {
        var inventory = new LinkedHashMap<>(stock);
        inventory.putIfAbsent("hull", count);
        var budget = new PlanningBudget(0, work, work, 8192, 128L << 20, () -> false, System::nanoTime);
        var request = new RequestPlanningWork<>(null, catalog, "T", count, inventory, Set.of(), null, true, false,
                "REPORT_MISSING_ITEMS", new CatalystPolicy(4096, 1024), true, true, budget, () -> false,
                report -> { throw new AssertionError("Unexpected fallback " + report); });
        try (var scheduler = new PlanningScheduler(1, 2, 4096, 2_000_000)) {
            var p = scheduler.submit(request, budget).get(20, TimeUnit.SECONDS);
            if (request.fallbackMode() || p.amount() != count || !p.missing().equals(missing) ||
                    !(missing.isEmpty() ? p.status().executable() : p.status().conditionalPreview()))
                throw new AssertionError("Order " + count + " stock " + (inventory.size() > 16 ? inventory.size() + " keys" : inventory) + " expected " + missing +
                        " got " + p.status() + " " + p.missing());
            var paid = new LinkedHashMap<>(inventory);
            missing.forEach((k, v) -> paid.merge(k, v, Math::addExact));
            p.initial().forEach((key, uses) -> {
                if (paid.getOrDefault(key, 0L) < uses) throw new AssertionError("Unfunded " + key);
            });
            var plan = new GraphPlan<>(p.target(), p.amount(), p.preserveSeeds(), p.steps(), p.recipes(),
                    p.initialExact(), p.seeds(), Map.of(), PlanningStatus.funded(), 0, 0);
            PlanVerifier.verify(plan);
            PlanVerifier.verifyRuntimeInventory(plan);
        } finally {
            request.close();
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked " + budget.reservedBytes());
    }

    private static void startupBoundary(boolean reserve, boolean repair) {
        var slot = new Input<>(1, List.of(tool(NEW), tool(WORN)), InputMode.MIXED);
        var hull = new Input<>(1, List.of(new Candidate<>(new Amount<>("hull", 1), null, false)));
        var entries = new ArrayList<CapturedCatalog.Entry<String>>();
        entries.add(new CapturedCatalog.Entry<>("T", "T", new CapturedRecipe<>(
                List.of(slot, slot, hull), List.of(new Amount<>("T", 1)), false, false)));
        if (repair) {
            // Real product feedback can recreate a tool. With only 123 hulls
            // the order cannot also spend a delivered T on this repair.
            var product = new Input<>(1, List.of(new Candidate<>(new Amount<>("T", 1), null, false)));
            entries.add(new CapturedCatalog.Entry<>("repair", "repair", new CapturedRecipe<>(
                    List.of(product), List.of(new Amount<>(WORN, 1)), false, false)));
        }
        var budget = new PlanningBudget(0, 4_000_000, 4_000_000, 8192, 128L << 20, () -> false, System::nanoTime);
        Map<String, Long> seeds = reserve ? Map.of(WORN, 1L) : Map.of();
        try (var work = new CapturedStatePlanning<>(entries, "T", 123, Map.of(NEW, 1L, WORN, 1L, "hull", 123L),
                Set.of(), seeds, true, true, budget)) {
            while (!work.step()) {}
            var plan = work.result();
            if ((plan == null) != (reserve || repair)) throw new AssertionError("Startup boundary " + reserve + "/" + repair);
            if (plan != null) {
                PlanVerifier.verify(plan);
                PlanVerifier.verifyRuntimeInventory(plan);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Startup storage");
    }

    public static void main(String[] args) throws Exception {
        startupBoundary(false, false);
        startupBoundary(true, false);
        startupBoundary(false, true);
        var normal = catalog(false, false, false);
        var worn = Map.of(WORN, 1L);
        verify(normal, 246, worn, Map.of());
        verify(normal, 247, worn, Map.of(NEW, 1L));
        verify(normal, 502, worn, Map.of(NEW, 1L));
        verify(normal, 503, worn, Map.of(NEW, 2L));
        verify(normal, 400, Map.of(), Map.of(NEW, 2L));
        verify(normal, 400, Map.of(NEW, 1L), Map.of(NEW, 1L));
        verify(normal, 400, Map.of(NEW, 1L, WORN, 1L), Map.of());
        verify(normal, 400, Map.of(NEW, 2L), Map.of());
        verify(normal, 400, Map.of(WORN, 1L, "hull", 399L), Map.of(NEW, 1L, "hull", 1L));
        verify(catalog(true, false, false), 400, worn, Map.of(NEW, 1L));
        verify(catalog(false, false, true), 400, worn, Map.of(NEW, 1L));
        verify(catalog(true, false, true), 400, worn, Map.of(NEW, 1L));
        // 94 tool families exceed the ordinary support selector. Indexing
        // every unrelated material again used to consume the entire retry.
        var stock = new LinkedHashMap<>(worn);
        for (int i = 0; i < 3600; i++) stock.put("unrelated" + i, 1L);
        verify(catalog(false, false, true, 4900), 400, stock, Map.of(NEW, 1L), 67_108_864);
        // Two simultaneous slots cannot share one physical tool on the same run.
        for (boolean reverse : List.of(false, true)) {
            var pair = catalog(reverse, true, false);
            verify(pair, 1, Map.of(), Map.of(NEW, 2L));
            verify(pair, 1, worn, Map.of(NEW, 1L));
            verify(pair, 123, worn, Map.of(NEW, 1L));
            // 246 + 256 covers 494 uses on paper. The worn tool cannot
            // participate in firing 247, which still needs two entities.
            verify(pair, 247, worn, Map.of(NEW, 2L));
        }
        System.out.println("NextWearRefillTest PASS");
    }
}
