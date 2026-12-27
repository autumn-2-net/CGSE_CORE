// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** Public API, no test hooks or scheduling races. Run one scenario per argument. */
public final class CompilerBoundaryTest {
    private static GraphCompiler<String> compiler() {
        List<GraphRecipe<String>> list = new ArrayList<>();
        for (String key : List.of("A", "B")) {
            var slot = new GraphRecipe.Slot<>(key, 1);
            list.add(new GraphRecipe<>("r" + key, "host" + key, List.of(slot), Map.of("T", 1L)));
        }
        return new GraphCompiler<>(list);
    }
    private static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000, () -> false);
    }
    private static String selected(GraphCompiler.Compiled<String> view) {
        return view.selected().get("T").id();
    }
    private static void check(boolean ok, String cause) {
        if (!ok) throw new AssertionError(cause);
    }
    private static void input(String scenario) {
        var c = compiler();
        Map<String,Integer> choices = new HashMap<>();
        Set<String> excluded = new HashSet<>();
        var changed = new AtomicBoolean();
        var b = new PlanningBudget(0, 100_000, () -> {
            if (changed.compareAndSet(false, true)) {
                if (scenario.equals("choices")) choices.put("T", 1);
                else excluded.add("rA");
            }
            return false;
        });
        var before = c.compile("T", choices, excluded, b);
        check(changed.get(), "no budget checkpoint");
        var after = c.compile("T", Map.copyOf(choices), Set.copyOf(excluded), budget());
        var fresh = compiler().compile("T", Map.copyOf(choices), Set.copyOf(excluded), budget());
        System.out.printf("%s first=%s cached=%s fresh=%s%n", scenario, selected(before), selected(after), selected(fresh));
        check(selected(before).equals("rA"), "compile must freeze input before any callbacks");
        check(selected(fresh).equals("rB"), "control source");
        check(selected(after).equals(selected(fresh)), "prior selection published under a different key");
    }
    private static void stop(boolean warm) {
        var c = compiler();
        if (warm) c.compile("T", Map.of(), Set.of(), budget());
        var b = budget();
        b.cancel();
        try {
            c.compile("T", Map.of(), Set.of(), b);
            throw new AssertionError("cancelled compile returned successfully; warm=" + warm);
        } catch (CancellationException expected) {
            System.out.println("cancel warm=" + warm + " compile=" + b.compilationWork());
        }
    }
    private static void domain() {
        var c = compiler();
        var additional = new LinkedHashSet<>(List.of("A","B"));
        try (var w = c.beginDomain("T", additional, GraphMode.ACYCLIC, budget())) {
            additional.clear();
            while (!w.step()) {}
            check(w.result().mode() == GraphMode.ACYCLIC, "mode");
        }
    }
    private static void publication() {
        var c = compiler();
        GraphCompiler.Compiled<String> compiled;
        try (var w = c.begin("T", Map.of(), Set.of(), budget())) {
            while (!w.step()) {}
            compiled = w.result();
        }
        var selected = new LinkedHashMap<>(compiled.selected());
        var members = new ArrayList<>(compiled.regions().get(0).recipes());
        var regions = new ArrayList<>(compiled.regions());
        regions.set(0, new GraphCompiler.Region<>(members, regions.get(0).cyclic()));
        var recipes = new LinkedHashMap<>(compiled.recipes());
        var transfer = new GraphCompiler.Compiled<>(recipes, selected, regions);
        c.publish("T", Map.of(), Set.of(), transfer);
        selected.clear(); recipes.clear(); regions.clear(); members.clear();
        check(compiled.equals(c.cached("T", Map.of(), Set.of())), "public cache borrowed the caller's containers");
        var cached = c.compile("T", Map.of(), Set.of(), budget());
        check(compiled.equals(cached), "published view retains mutable caller collections");
    }
    private static void memory() {
        var c = compiler();
        var b = new PlanningBudget(0, 100_000, 1, () -> false, System::nanoTime);
        try (var ignored = c.beginDomain("T", Set.of("A","B"), GraphMode.ACYCLIC, b)) {
            throw new AssertionError("unadmitted public root copy");
        } catch (PlanningBudget.Exhausted e) {
            check(e.limit() == PlanningBudget.Limit.MEMORY_LIMIT && b.reservedBytes() == 0, "root memory accounting");
        }
        try (var w = c.beginDomain("T", Set.of("A","B"), GraphMode.FULL, budget())) {
            check(w.step(), "FULL needs no traversal");
        }
    }
    private static void weight() {
        var c = compiler();
        var choices = new LinkedHashMap<String,Integer>();
        // The selected graph stays tiny even when we retain independent source preferences.
        for (int i = 0; i < 17_000; ++i) choices.put("unused" + i, i);
        c.compile("T", choices, Set.of(), budget());
        choices.put("T", 1);
        c.compile("T", choices, Set.of(), budget());
        var observed = c.cacheMetrics().caches().get("compiled");
        System.out.println(observed);
        check(observed.entries() <= 1, "both keys with 34,001 preferences fit the 32,768-unit cache");
    }
    public static void main(String[] args) {
        if (args.length == 0)
            args = new String[]{"choices", "excluded", "cold", "warm", "domain", "publication", "weight", "memory"};
        for (String scenario : args) switch (scenario) {
            case "choices", "excluded" -> input(scenario);
            case "cold" -> stop(false);
            case "warm" -> stop(true);
            case "domain" -> domain();
            case "publication" -> publication();
            case "weight" -> weight();
            case "memory" -> memory();
            default -> throw new IllegalArgumentException(scenario);
        }
    }
}
