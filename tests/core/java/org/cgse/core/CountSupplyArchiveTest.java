// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.util.*;

/** The two sides of the same resource trade pass separate physical checks. */
public final class CountSupplyArchiveTest {
    private static final Map<String, Long> STOCK = Map.of("s", 1L, "a", 7L, "b", 12L);
    private static final Set<Map<String, Long>> BILLS = Set.of(Map.of("a", 14L), Map.of("b", 9L));

    private static GraphRecipe<String> step(int common, String id, String input, Map<String, Long> more,
                                            Map<String, Long> outputs) {
        var ports = new ArrayList<GraphRecipe.Slot<String>>();
        ports.add(new GraphRecipe.Slot<>(input, 1));
        for (int i = 0; i < common; i++) ports.add(new GraphRecipe.Slot<>("0common" + i, 1L));
        new TreeMap<>(more).forEach((key, n) -> ports.add(new GraphRecipe.Slot<>(key, n)));
        return new GraphRecipe<>(id, id, ports, outputs);
    }

    private static GraphCompiler<String> ring(int length, int common) {
        var rules = new ArrayList<GraphRecipe<String>>();
        rules.add(step(common, "red", "s", Map.of("a", 3L, "b", 1L), Map.of("p1", 1L)));
        rules.add(step(common, "blue", "s", Map.of("a", 1L, "b", 3L), Map.of("p1", 1L)));
        for (int i = 1; i < length; i++)
            rules.add(step(0, "chain" + i, "p" + i, Map.of(), Map.of("p" + (i + 1), 1L)));
        rules.add(step(0, "finish", "p" + length, Map.of(), Map.of("s", 1L, "goal", 1L)));
        return new GraphCompiler<>(rules);
    }

    private static void check(GraphPlan<String> plan, String point, int common) {
        var rows = new ArrayList<>(List.of(plan));
        rows.addAll(plan.alternatives());
        var bills = new HashSet<Map<String, Long>>();
        for (var choice : rows) {
            if (!PlanRetention.preview(choice) || !choice.target().equals("goal") || choice.amount() != 7 ||
                    choice != plan && !choice.alternatives().isEmpty() || !bills.add(choice.missing()))
                throw new AssertionError("Invalid choice at " + point);
            PlanVerifier.verify(choice.fundedForVerification());
            var flow = SequenceSummary.of(choice.steps(), choice.recipes());
            if (flow.delta("goal").intValueExact() != 7 || flow.delta("s").signum() != 0 ||
                    flow.required("s").intValueExact() != 1) throw new AssertionError("Invalid startup");
            for (var e : choice.initial().entrySet()) {
                long gap = Math.max(0, e.getValue() - STOCK.getOrDefault(e.getKey(), 0L));
                if (gap != choice.missing().getOrDefault(e.getKey(), 0L)) throw new AssertionError("Wrong credit");
            }
        }
        var expected = new HashSet<Map<String, Long>>();
        for (var bill : BILLS) {
            var need = new LinkedHashMap<>(bill);
            for (int i = 0; i < common; i++) need.put("0common" + i, 7L);
            expected.add(need);
        }
        if (!bills.equals(expected)) throw new AssertionError(point + " lost paid combination " + bills);
    }

    private static Object read(Object o, String field) throws Exception {
        Field f = o.getClass().getDeclaredField(field);
        f.setAccessible(true);
        return f.get(o);
    }

    private static void run(String point, int common) throws Exception {
        boolean owner = point.startsWith("owner");
        var compiler = ring(owner ? 194 : 4, common);
        boolean[] expire = {false};
        var b = new PlanningBudget(1000, 1_800_000, 1_800_000, 8192, 64L << 20,
                () -> false, () -> expire[0] ? 2_000_000_000L : 0L, true);
        var graph = new GraphPlanningWork<>(compiler, "goal", 7, STOCK, true, true, b)
                .catalysts(CatalystPolicy.MINIMAL);
        boolean reached = false;
        try (var direct = new CountSupplySearch<>(compiler, "goal", 7, STOCK, Set.of(), true, b, 0)) {
            CountSupplySearch<?> last = null;
            while (!(owner ? graph.step() : direct.step())) {
                var active = owner ? (CountSupplySearch<?>) read(graph, "supplySearch") : direct;
                if (active != null) last = active;
                boolean handed = last != null && active == null;
                if (active == null && !handed) continue;
                var phase = handed ? "Transfer" : read(active, "phase").toString();
                if (!point.endsWith(phase)) continue;
                reached = true;
                if (!last.blocked()) throw new AssertionError("Missing inventory proof");
                long paid = b.nodes();
                if (owner) {
                    expire[0] = true;
                    var plan = graph.limited(new PlanningBudget.Exhausted(PlanningBudget.Limit.TIMEOUT));
                    if (!graph.originalProofComplete() || graph.result() != plan) throw new AssertionError("Owner receipt");
                    check(plan, point, common);
                } else check(direct.result(), point, common);
                if (paid != b.nodes()) throw new AssertionError("Billed a second replay");
                break;
            }
            if (!reached) {
                if (!point.endsWith("Full")) throw new AssertionError("Did not reach " + point + " " + b.diagnostics());
                check(owner ? graph.result() : direct.result(), point, common);
            }
        } finally {
            graph.close();
            if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
        }
    }

    public static void main(String[] args) throws Exception {
        for (String point : args.length == 0 ? new String[]{"directFull", "ownerFull", "directCOMPARE", "ownerCOMPARE",
                "directPUBLISH", "ownerPUBLISH", "ownerTransfer"} : args) {
            run(point, 0);
            // A common prefix can hide even the last differing raw input.
            // The relay is long enough to also expose a futile stocked-lot
            // trial when raw materials with zero stock are mandatory.
            run(point, 39);
            run(point, 209);
        }
    }
}
