// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/** Measure work from a physical receipt to dispatch, including unsuccessful ticks. */
public final class JitWakeLatencyTest {
    public static void main(String[] args) {
        // Report the full comparison even if a baseline misses the latency bound.
        var misses = new ArrayList<String>();
        for (var backend : GraphJobRuntime.Backend.values()) {
            for (int size : new int[] {128, 1000, 4096}) chain(backend, size, misses);
            for (int sources : new int[] {1, 4}) fanOut(backend, sources, misses);
        }
        check(misses.isEmpty(), "Delayed dispatches " + misses);
    }

    private static void chain(GraphJobRuntime.Backend backend, int size, List<String> misses) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < size; i++) {
            String id = "step" + i;
            recipes.put(id, new GraphRecipe<>(id, id,
                    List.of(new GraphRecipe.Slot<>("tool" + i, 1), new GraphRecipe.Slot<>("material", 1)),
                    Map.of("product", 1L, "tool" + (i + 1), 1L)));
        }
        var host = new Host(backend, recipes, size, Map.of("tool0", 1L, "material", (long) size));
        long sum = 0, max = 0, maxTicks = 0, afterReload = 0;
        int delayed = 0;
        check(host.next().equals("step0"), "Expected initial tool");
        for (int i = 1; i < size; i++) {
            String key = "tool" + i;
            host.receive("product", 1);
            check(host.runtime.accept(key, 1, true) == 1, "Missing tool obligation");
            check(host.tick() == 0, "A simulated return funded a dispatch");
            if (i == 1) {
                // More than three missed-notification probes. With no other
                // work, the scheduler can recheck and resubscribe directly.
                long start = host.runtime.checks();
                for (int delay = 0; delay < 75; delay++)
                    check(host.tick() == 0, "Unpaid dispatch during input wait");
                if (backend == GraphJobRuntime.Backend.JIT_GRAPH)
                    check(host.runtime.checks() - start == 75, "Empty probes took a dispatch turn");
            }
            if (i == size / 2) {
                host.runtime = new GraphJobRuntime<>(host.runtime.snapshot());
                check(host.runtime.backend() == backend && host.runtime.committedRuns().size() == i,
                        "Reload changed backend or accepted prefix");
                check(host.runtime.held(key) == 0 && host.runtime.inFlight(key) == 1, "Reload changed tool ownership");
            }
            host.receive(key, 1);
            long before = host.runtime.checks(), tick = host.tick;
            check(host.next().equals("step" + i), "Out of order at " + key);
            long checks = host.runtime.checks() - before;
            if (i == size / 2) afterReload = checks;
            sum += checks;
            max = Math.max(max, checks);
            maxTicks = Math.max(maxTicks, host.tick - tick);
            if (checks > 2) delayed++;
        }
        host.receive("product", 1);
        host.receive("tool" + size, 1);
        host.finish(Map.of("tool" + size, 1L));
        String label = backend + " chain=" + size;
        System.out.println(label + " receipts=" + (size - 1) + " checks=" + sum + " maxChecks=" + max
                + " maxTicks=" + maxTicks + " reloadChecks=" + afterReload + " overTwo=" + delayed);
        if (delayed != 0) misses.add(label);
    }

    private static void fanOut(GraphJobRuntime.Backend backend, int sources, List<String> misses) {
        int consumers = 128, ordinary = 64;
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        for (int i = 0; i < sources; i++) {
            String id = "source" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw", 1)),
                    Map.of("feed" + i, (long) consumers / sources)));
        }
        for (int i = 0; i < consumers + ordinary; i++) {
            String id = i < consumers ? "wake" + i : "ordinary" + i;
            String key = i < consumers ? "feed" + (i % sources) : "stock";
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(key, 1)), Map.of("product", 1L)));
        }
        var host = new Host(backend, recipes, consumers + ordinary, Map.of("raw", (long) sources, "stock", (long) ordinary));
        for (int i = 0; i < sources; i++) check(host.next().startsWith("source"), "Missing producer");
        // Leave all feeds in flight while the initial scan reaches ordinary work.
        check(host.next().startsWith("ordinary"), "Unreturned feed spent");
        host.receive("product", 1);
        for (int i = 0; i < sources; i++) host.receive("feed" + i, consumers / sources);
        long before = host.runtime.checks(), firstWake = 0, firstOrdinary = 0;
        int ordinaryLeft = ordinary - 1, consecutive = 0, maxBypass = 0;
        for (int i = 1; i < consumers + ordinary; i++) {
            String id = host.next();
            long sinceReceipt = host.runtime.checks() - before;
            if (id.startsWith("wake")) {
                if (firstWake == 0) firstWake = sinceReceipt;
                if (ordinaryLeft > 0) maxBypass = Math.max(maxBypass, ++consecutive);
            } else {
                if (firstOrdinary == 0) firstOrdinary = sinceReceipt;
                ordinaryLeft--;
                consecutive = 0;
            }
            host.receive("product", 1);
        }
        host.finish(Map.of());
        String label = backend + " fanOut=" + consumers + " sources=" + sources;
        System.out.println(label + " firstWakeChecks=" + firstWake + " firstOrdinaryChecks=" + firstOrdinary
                + " maxBypass=" + maxBypass);
        // Even half a fan-out without any ordinary progress would indicate starvation.
        if (firstWake > 2 || maxBypass >= consumers / 2) misses.add(label);
    }

    private static final class Host implements GraphJobRuntime.Adapter<String> {
        GraphJobRuntime<String> runtime;
        final Map<String, Long> refunds = new LinkedHashMap<>();
        long tick, delivered;
        String last;

        Host(GraphJobRuntime.Backend backend, Map<String, GraphRecipe<String>> recipes, int amount, Map<String, Long> initial) {
            var steps = new ArrayList<PlanStep>();
            recipes.keySet().forEach(id -> steps.add(new PlanStep.Batch(id, 1)));
            var plan = new GraphPlan<>("product", amount, false, new PlanStep.Sequence(steps), recipes,
                    initial, Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
            runtime = new GraphJobRuntime<>(plan, initial, Map.of(), Map.of(), backend);
        }

        // One dispatch per tick. A fixed clock isolates scheduler work from wall-clock jitter.
        int tick() { return runtime.tick(this, tick++, 1, () -> 0L); }

        String next() {
            for (int i = 0; i < 256; i++) if (tick() == 1) return last;
            throw new AssertionError("No dispatch after " + last + " in " + runtime.backend() + " " + runtime.reason());
        }

        void receive(String key, long amount) {
            check(runtime.accept(key, amount, false) == amount, "Lost actual receipt " + key);
        }

        void finish(Map<String, Long> expectedRefunds) {
            for (int i = 0; i < 4 && !runtime.finished(); i++) check(tick() == 0, "Unexpected extra dispatch");
            check(runtime.state() == GraphJobRuntime.State.COMPLETED && delivered == runtime.plan().amount(),
                    "Incomplete delivery");
            check(runtime.committedRuns().equals(runtime.plan().patternTimes()), "Accepted recipe counts changed");
            check(refunds.equals(expectedRefunds) && runtime.expected().isEmpty(), "Unsettled physical outputs");
        }

        public long capacity(GraphRecipe<String> recipe, long requested) { return Math.min(1, requested); }
        public GraphJobRuntime.Outcome push(GraphRecipe<String> recipe, long runs, Map<String, Long> inputs) {
            check(runs == 1 && inputs.equals(recipe.inputs()), "Wrong physical inputs");
            last = recipe.id();
            return GraphJobRuntime.Outcome.ACCEPTED;
        }
        public long deliver(String key, long amount) {
            check(key.equals("product"), "Unexpected delivery");
            delivered += amount;
            return amount;
        }
        public long refund(String key, long amount) {
            refunds.merge(key, amount, Long::sum);
            return amount;
        }
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
