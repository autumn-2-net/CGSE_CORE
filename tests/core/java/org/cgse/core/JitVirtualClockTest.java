// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;
import org.cgse.core.JitMachineSimulation.Result;

/** Compare both clocks on the real runtime, including empty checks and worker handoffs. */
public final class JitVirtualClockTest {
    private static final Costs COSTS = new Costs(91, 19, 31, 79, 43, 700);

    public static void main(String[] args) {
        for (var backend : Backend.values()) {
            deadline(backend);
            pipeline(backend);
            waiting(backend);
            longWait(backend);
        }
        templates();
        System.out.println("JitVirtualClockTest PASS");
    }

    private static GraphPlan<String> line(int runs) {
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", runs), new PlanStep.Batch("b", runs)));
        return new GraphPlan<>("out", runs, false, steps,
                Map.of("a", recipe("a", "raw", Map.of("part", 1L)), "b", recipe("b", "part", Map.of("out", 1L))),
                Map.of("raw", (long) runs), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static void waiting(Backend backend) {
        var plan = line(1);
        var providers = Map.of("a", new Provider("a", 83), "b", new Provider("b", 11));
        // An idle subscriber still gets JIT's periodic 20-tick probe before the first receipt.
        var result = compare(plan, backend, providers, 8, -1, COSTS, Pump.BEFORE, 0);
        check(result.ticks() == 94 && result.machines().get("b").first() == 83 &&
                result.skippedTicks() > 0, "return wake " + result);
        if (backend == Backend.JIT_GRAPH) check(result.executedTicks() >= 7, "missed periodic probes");
        for (boolean fast : new boolean[] {false, true}) {
            try {
                new JitMachineSimulation(plan, backend, providers).run(8, 93, -1, fast, COSTS);
                throw new AssertionError("completed past simulation horizon");
            } catch (AssertionError failure) {
                if (!failure.getMessage().contains("tick 93 timeout")) throw failure;
            }
        }
    }

    private static GraphRecipe<String> recipe(String id, String input, Map<String, Long> outputs) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(input, 1)), outputs);
    }

    private static GraphPlan<String> single(int runs) {
        return new GraphPlan<>("out", runs, false, new PlanStep.Batch("a", runs),
                Map.of("a", recipe("a", "raw", Map.of("out", 1L))), Map.of("raw", (long) runs),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
    }

    private static void deadline(Backend backend) {
        // Two synchronous pushes exhaust exactly 2 ms, although the count budget allows six.
        var plan = single(6);
        var providers = Map.of("a", new Provider("a", 0));
        var costs = new Costs(101, 110_000, 140_000, 400_000, 350_000, 0);
        var free = new JitMachineSimulation(plan, backend, providers).run(8, 10, -1);
        var timed = compare(plan, backend, providers, 8, -1, costs, Pump.BEFORE, 0);
        check(free.ticks() == 0 && timed.ticks() == 3 && timed.machines().get("a").finish() == 2,
                "dispatch deadline " + timed);
        check(timed.checks() == 7 && timed.probes() == 6 && timed.receipts() == 6 &&
                timed.ownerNanos() == 6_110_404, "synchronous cost " + timed);
    }

    private static void pipeline(Backend backend) {
        var plan = line(13);
        var providers = Map.of("a", new Provider("a", 2, 2, n -> n % 2 == 0 ? 7 : 53, 0),
                "b", new Provider("b", 1, 1, n -> 13, 82));
        for (int budget : new int[] {1, 8}) {
            var result = compare(plan, backend, providers, budget, 4, COSTS, Pump.BEFORE, 0);
            check(result.skippedTicks() > 0 && result.reordered() > 0 && result.partialGrants() > 0 &&
                    result.probes() > result.dispatches() && result.machines().get("b").first() >= 82,
                    "provider retry or reload " + result);
        }
    }

    private static void longWait(Backend backend) {
        var plan = single(1);
        var small = compare(plan, backend, Map.of("a", new Provider("a", 301)), 8, 97, COSTS, Pump.BEFORE, 0);
        check(small.executedTicks() == 3, "expected dispatch, restore, receipt " + small);
        int duration = Integer.MAX_VALUE;
        var result = new JitMachineSimulation(plan, backend, Map.of("a", new Provider("a", duration)))
                .run(8, duration, 1_000_000_000, true, COSTS);
        check(result.ticks() == duration && result.checks() == duration + 2L && result.executedTicks() == 3 &&
                result.ownerNanos() == (duration + 1L) * (91 + 19) + 19 + 31 + 79 + 43 &&
                result.machines().get("a").busy() == duration, "idle accounting " + result);
        System.out.printf("CLOCK backend=%s ticks=%d executed=%d skipped=%d checks=%d ownerNanos=%d%n",
                backend, result.ticks(), result.executedTicks(), result.skippedTicks(), result.checks(), result.ownerNanos());
    }

    private static void templates() {
        var body = new PlanStep.Sequence(List.of(new PlanStep.Batch("a", 1), new PlanStep.Batch("b", 1)));
        var plan = new GraphPlan<>("out", 8, true, new PlanStep.Repeat(body, 8),
                Map.of("a", recipe("a", "raw", Map.of("part", 1L)),
                        "b", recipe("b", "part", Map.of("out", 1L, "raw", 1L))),
                Map.of("raw", 1L), Map.of("raw", 1L), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var providers = Map.of("a", new Provider("a", 1, 1, n -> 43, 17), "b", new Provider("b", 6));
        for (var pump : Pump.values()) {
            var result = compare(plan, Backend.JIT_GRAPH, providers, 8, -1, COSTS, pump, 7);
            check(result.refunds().equals(Map.of("raw", 1L)), "lost seed");
            check(result.workerNanos() == result.workerTasks() * 700 && (pump == Pump.OFF ?
                    result.workerTasks() == 0 : result.templates().installed() > 0), "template handoff " + result);
        }
        var late = compare(plan, Backend.JIT_GRAPH, providers, 8, 33, COSTS, Pump.BEFORE, 55);
        check(late.templates().discarded() > 0 && late.workerTasks() > 0, "old worker survived restore " + late);
    }

    private static Result compare(GraphPlan<String> plan, Backend backend, Map<String, Provider> providers,
                                  int budget, int restoreAt, Costs costs, Pump pump, int delay) {
        var slow = new JitMachineSimulation(plan, backend, providers).run(budget, 2000, restoreAt, false, costs, pump, delay);
        var fast = new JitMachineSimulation(plan, backend, providers).run(budget, 2000, restoreAt, true, costs, pump, delay);
        check(slow.skippedTicks() == 0 && slow.ticks() == fast.ticks() && slow.dispatches() == fast.dispatches() &&
                slow.checks() == fast.checks() && slow.peakFlights() == fast.peakFlights() &&
                slow.partialGrants() == fast.partialGrants() && slow.reordered() == fast.reordered() &&
                slow.machines().equals(fast.machines()) && slow.refunds().equals(fast.refunds()) &&
                slow.probes() == fast.probes() && slow.receipts() == fast.receipts() &&
                slow.workerTasks() == fast.workerTasks() && slow.templates().equals(fast.templates()) &&
                slow.ownerNanos() == fast.ownerNanos() && slow.workerNanos() == fast.workerNanos(),
                backend + " " + pump + " tick=" + slow + " event=" + fast);
        return fast;
    }

    private static void check(boolean ok, String message) { if (!ok) throw new AssertionError(message); }
}
