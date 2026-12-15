// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Deterministic physical return stress. Pass --large for the wide plans. */
public final class JitWideWakeTest {
    public static void main(String[] args) {
        boolean large = args.length == 1 && args[0].equals("--large");
        if (!large && args.length != 0) throw new IllegalArgumentException("Expected --large or no arguments");
        for (var backend : GraphJobRuntime.Backend.values()) {
            chain(backend, large ? 16_384 : 1024);
            fanOut(backend, large ? 65_536 : 1024, 1);
            fanOut(backend, large ? 32_768 : 1024, large ? 64 : 16);
        }
    }

    private static void chain(GraphJobRuntime.Backend backend, int size) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < size; i++) {
            String output = i + 1 == size ? "product" : "state" + (i + 1);
            add(recipes, "step" + i, "state" + i, 1, output, 1);
        }
        var host = new Host(backend, recipes, 1, Map.of("state0", 1L));
        check(host.next().equals("step0"), "Invalid start");
        long maxChecks = 0, maxTicks = 0;
        for (int i = 1; i < size; i++) {
            String key = "state" + i;
            check(host.runtime.accept(key, 1, true) == 1, "Missing state in flight");
            check(host.tick(1) == 0, "Simulated receipt funded a dispatch");
            if (i == size / 2) host.reload();
            host.receive(key, 1);
            long checks = host.checks, tick = host.time;
            check(host.next().equals("step" + i), "Wrong state transition");
            maxChecks = Math.max(maxChecks, host.checks - checks);
            maxTicks = Math.max(maxTicks, host.time - tick);
        }
        host.receive("product", 1);
        host.finish();
        System.out.println(backend + " chain=" + size + " totalChecks=" + host.checks
                + " maxWakeChecks=" + maxChecks + " maxWakeTicks=" + maxTicks);
        check(maxChecks <= 2 && maxTicks == 1, "Chain return stalled behind the initial scan");
    }

    private static void fanOut(GraphJobRuntime.Backend backend, int size, int keys) {
        int ordinary = size / 16;
        int perKey = size / keys;
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < keys; i++) add(recipes, "source" + i, "raw", 1, "feed" + i, 2L * perKey);
        for (int i = 0; i < size; i++) add(recipes, "consumer" + i, "feed" + (i % keys), 2, "product", 1);
        for (int i = 0; i < ordinary; i++) add(recipes, "ordinary" + i, "stock", 1, "product", 1);
        var host = new Host(backend, recipes, size + ordinary, Map.of("raw", (long) keys, "stock", (long) ordinary));
        for (int i = 0; i < keys; i++) check(host.next().startsWith("source"), "Missing source");
        // Withhold every feed until the scan has crossed the entire fan-out.
        check(host.next().startsWith("ordinary"), "Premature consumer dispatch");
        host.receive("product", 1);
        int ordinaryLeft = ordinary - 1, consumed = 0, bypass = 0, maxBypass = 0;
        long maxWake = 0;
        for (int wave = 0; wave < 4; wave++) {
            // Each odd fragment leaves one unusable unit or completes the preceding pair.
            // Stride five permutes the power-of-two source set in a different order each wave.
            long fragment = perKey / 2 + (wave % 2 == 0 ? -1 : 1);
            for (int i = 0; i < keys; i++) {
                int key = Math.floorMod(wave - 1 - i * 5, keys);
                host.receive("feed" + key, fragment);
            }
            int funded = (wave + 1) * size / 4 - (wave % 2 == 0 ? keys : 0);
            long before = host.checks;
            boolean first = true;
            while (consumed < funded || ordinaryLeft > 0) {
                if (host.next().startsWith("ordinary")) {
                    check(--ordinaryLeft >= 0, "Ordinary work repeated");
                    bypass = 0;
                } else {
                    if (first) maxWake = Math.max(maxWake, host.checks - before);
                    first = false;
                    if (ordinaryLeft > 0) maxBypass = Math.max(maxBypass, ++bypass);
                    check(++consumed <= funded, "Unfunded partial return spent");
                    // Save with partial supply still held, sources outstanding and a product in flight.
                    if (consumed == size / 8) host.reload();
                }
                host.receive("product", 1);
            }
            if (wave < 3) {
                // Give unfunded consumers a chance to subscribe again before the next wave.
                for (int i = consumed; i < size; i += 4096) check(host.tick(4096) == 0, "Overspent a fragment");
                for (int i = 0; i < keys; i++) {
                    check(host.runtime.held("feed" + i) == 1 - wave % 2, "Wrong feed remainder");
                }
            }
        }
        host.finish();
        System.out.println(backend + " subscribers=" + size + " keys=" + keys + " ordinary=" + ordinary
                + " totalChecks=" + host.checks + " maxWakeChecks=" + maxWake + " maxBypass=" + maxBypass);
        check(maxWake <= 2 && maxBypass <= 1, "Wave delayed a receipt or starved ordinary work");
    }

    private static void add(Map<String, GraphRecipe<String>> recipes, String id, String input, long need,
                            String output, long made) {
        recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, need)), Map.of(output, made)));
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        GraphJobRuntime<String> runtime;
        final Set<String> accepted = new HashSet<>();
        final Map<String, Long> stock, flights = new HashMap<>();
        long checks, time, delivered;
        String last;

        Host(GraphJobRuntime.Backend backend, Map<String, GraphRecipe<String>> recipes, long target, Map<String, Long> initial) {
            var steps = new ArrayList<PlanStep>();
            recipes.keySet().forEach(id -> steps.add(new PlanStep.Batch(id, 1)));
            var plan = new GraphPlan<>("product", target, false, new PlanStep.Sequence(steps), recipes,
                    initial, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            stock = new HashMap<>(initial);
            runtime = new GraphJobRuntime<>(plan, initial, Map.of(), Map.of(), backend);
        }

        void reload() {
            var backend = runtime.backend();
            runtime = new GraphJobRuntime<>(runtime.snapshot());
            check(runtime.backend() == backend && runtime.committedRuns().keySet().equals(accepted), "Lost accepted work");
            check(runtime.owned().equals(stock) && runtime.inFlight().equals(flights), "Lost ownership on reload");
        }

        int tick(int budget) {
            long before = runtime.checks();
            int pushed = runtime.tick(this, time++, budget, () -> 0L);
            checks += runtime.checks() - before;
            return pushed;
        }

        String next() {
            // Allow a complete initial scan at the smaller backend check budget.
            int limit = runtime.plan().recipes().size() / 32 + 4;
            for (int i = 0; i < limit; i++) if (tick(1) == 1) return last;
            throw new AssertionError(runtime.backend() + " stalled after " + last + " " + runtime.reason());
        }

        void finish() {
            for (int i = 0; i < 4 && !runtime.finished(); i++) check(tick(1) == 0, "Extra dispatch");
            check(runtime.state() == GraphJobRuntime.State.COMPLETED && delivered == runtime.plan().amount(), "Incomplete");
            check(accepted.size() == runtime.plan().recipes().size() &&
                    runtime.committedRuns().equals(runtime.plan().patternTimes()), "Recipe totals changed");
            check(stock.isEmpty() && flights.isEmpty() && runtime.owned().isEmpty() && runtime.expected().isEmpty(),
                    "Unsettled resources");
        }

        static void spend(Map<String, Long> account, String key, long amount) {
            long available = account.getOrDefault(key, 0L);
            check(amount > 0 && available >= amount, "Physical balance underflow");
            if (available == amount) account.remove(key);
            else account.put(key, available - amount);
        }

        void receive(String key, long amount) {
            spend(flights, key, amount);
            check(runtime.accept(key, amount, false) == amount, "Rejected physical return");
            stock.merge(key, amount, Long::sum);
        }

        public long capacity(GraphRecipe<String> recipe, long requested) { return Math.min(1, requested); }
        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            check(runs == 1 && inputs.equals(recipe.inputs()) && accepted.add(recipe.id()), "Invalid or duplicate dispatch");
            inputs.forEach((key, count) -> spend(stock, key, count));
            recipe.executionOutputs().forEach((key, count) -> flights.merge(key, count, Long::sum));
            last = recipe.id();
            return GraphJobRuntime.Outcome.ACCEPTED;
        }
        public long deliver(String key, long amount) {
            check(key.equals("product"), "Wrong target");
            spend(stock, key, amount);
            delivered += amount;
            return amount;
        }
        public long refund(String key, long amount) {
            throw new AssertionError("Unexpected surplus " + key);
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
