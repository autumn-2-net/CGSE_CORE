// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Dispatch;
import org.cgse.core.JitMachineSimulation.Provider;

/** Only pure virtual reads commute within a contested tool's payment order. */
public final class JitSharedReadTest {
    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) {
            independentReaders(reverse, -1);
            independentReaders(reverse, 25);
        }
        acrossConsumption(-1);
        acrossConsumption(42);
        splitPayment();
        physicalReturn();
        System.out.println("JitSharedReadTest PASS");
    }

    private static GraphRecipe<String> read(String id) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("raw" + id, 1, 0),
                new GraphRecipe.Slot<>("tool", 1, 1, true, true)), Map.of("tool", 1L, "out", 1L));
    }

    private static GraphRecipe<String> move(String id, String from, String to) {
        return new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>(from, 1)), Map.of(to, 1L));
    }

    private static void independentReaders(boolean reverse, int restore) {
        var a = new PlanStep.Batch("a", 8);
        var b = new PlanStep.Batch("b", 8);
        var steps = new PlanStep.Sequence(List.of(reverse ? b : a, reverse ? a : b, new PlanStep.Batch("finish", 1)));
        var recipes = Map.of("a", read("a"), "b", read("b"), "finish", move("finish", "tool", "out"));
        var plan = new GraphPlan<>("out", 17, false, steps, recipes,
                Map.of("rawa", 8L, "rawb", 8L, "tool", 1L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var sim = new JitMachineSimulation(plan, Backend.JIT_GRAPH, Map.of(
                "a", new Provider("a", 1, 1, n -> 10, 100), "b", new Provider("b", 10), "finish", new Provider("finish", 1)));
        var trace = sim.traceDispatches();
        var r = sim.run(8, 1000, restore, false, JitMachineSimulation.Costs.ZERO, JitMachineSimulation.Pump.AFTER, 0);
        check(r.machines().get("b").first() == 0 && r.ticks() == 180, "blocked sibling " + trace);
        check(trace.get(trace.size() - 1).recipe().equals("finish") && r.refunds().isEmpty(), "early final spend");
        System.out.printf("SHARED_READ reverse=%s restore=%d ticks=%d firstB=%d%n",
                reverse, restore, r.ticks(), r.machines().get("b").first());
    }

    private static void acrossConsumption(int restore) {
        // Both readers occur on both sides of the same payment. Each provider
        // could take its whole order, but the second pair needs a regenerated tool.
        var a = new PlanStep.Batch("a", 2);
        var b = new PlanStep.Batch("b", 1);
        var steps = new PlanStep.Sequence(List.of(a, b, new PlanStep.Batch("take", 1),
                new PlanStep.Batch("renew", 1), a, b, new PlanStep.Batch("finish", 1)));
        var recipes = Map.of("a", read("a"), "b", read("b"), "take", move("take", "tool", "spent"),
                "renew", move("renew", "spent", "tool"), "finish", move("finish", "tool", "out"));
        var plan = new GraphPlan<>("out", 7, false, steps, recipes, Map.of("rawa", 4L, "rawb", 2L, "tool", 1L),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var sim = new JitMachineSimulation(plan, Backend.JIT_GRAPH, Map.of(
                "a", new Provider("a", 1, 4, n -> 5, 0), "b", new Provider("b", 1, 4, n -> 5, 0),
                "take", new Provider("take", 1, 1, n -> 7, 40), "renew", new Provider("renew", 18),
                "finish", new Provider("finish", 1)));
        var trace = sim.traceDispatches();
        var result = sim.run(8, 200, restore);
        check(result.refunds().isEmpty() && trace.size() == 7, "merged across payment " + trace);
        check(trace.get(2).equals(new Dispatch(40, "take", 1, 7)) &&
                trace.get(3).equals(new Dispatch(47, "renew", 1, 18)), "incorrect payment " + trace);
        for (int i : new int[]{0, 1, 4, 5}) {
            var d = trace.get(i);
            check(d.tick() == (i < 2 ? 0 : 65) && d.runs() == (d.recipe().equals("a") ? 2 : 1),
                    "read crossed a payment or missed a return " + trace);
        }
        check(trace.get(6).recipe().equals("finish"), "spent before both readers");
    }

    private static void splitPayment() {
        // Two tools are payable immediately, but the second must still be
        // available for a reader whose provider comes online later.
        var pay = new PlanStep.Batch("pay", 1);
        var steps = new PlanStep.Sequence(List.of(pay, new PlanStep.Batch("a", 1), pay));
        var plan = new GraphPlan<>("out", 3, false, steps, Map.of("pay", move("pay", "tool", "out"), "a", read("a")),
                Map.of("rawa", 1L, "tool", 2L), Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        var sim = new JitMachineSimulation(plan, Backend.JIT_GRAPH, Map.of(
                "pay", new Provider("pay", 2, 2, n -> 5, 0), "a", new Provider("a", 1, 1, n -> 5, 20)));
        var trace = sim.traceDispatches();
        sim.run(8, 100, -1);
        check(trace.equals(List.of(new Dispatch(0, "pay", 1, 5), new Dispatch(20, "a", 1, 5),
                new Dispatch(20, "pay", 1, 5))), "merged payments across a read " + trace);
    }

    private static void physicalReturn() {
        // A temporarily removed tool is not a virtual token, even at zero net cost.
        var use = new GraphRecipe<>("use", "use", List.of(new GraphRecipe.Slot<>("tool", 1)),
                Map.of("tool", 1L, "out", 1L));
        var steps = new PlanStep.Sequence(List.of(new PlanStep.Batch("use", 1),
                new PlanStep.Batch("a", 1), new PlanStep.Batch("finish", 1)));
        var plan = new GraphPlan<>("out", 3, false, steps, Map.of("use", use, "a", read("a"),
                "finish", move("finish", "tool", "out")), Map.of("rawa", 1L, "tool", 1L), Map.of(), Map.of(),
                GraphPlan.Result.FEASIBLE, 0, 0);
        var sim = new JitMachineSimulation(plan, Backend.JIT_GRAPH, Map.of(
                "use", new Provider("use", 1, 1, n -> 17, 20), "a", new Provider("a", 5), "finish", new Provider("finish", 1)));
        var trace = sim.traceDispatches();
        sim.run(8, 100, 29);
        check(trace.equals(List.of(new Dispatch(20, "use", 1, 17), new Dispatch(37, "a", 1, 5),
                new Dispatch(37, "finish", 1, 1))), "crossed physical loan " + trace);
    }

    private static void check(boolean valid, String detail) {
        if (!valid) throw new AssertionError(detail);
    }
}
