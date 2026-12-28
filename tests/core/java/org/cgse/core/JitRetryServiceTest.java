// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import org.cgse.core.GraphJobRuntime.Backend;
import org.cgse.core.JitMachineSimulation.Costs;
import org.cgse.core.JitMachineSimulation.Provider;
import org.cgse.core.JitMachineSimulation.Pump;

/** A negative capacity probe cannot pay for queue service. */
public final class JitRetryServiceTest {
    public static void main(String[] args) {
        for (boolean reverse : new boolean[]{false, true}) reactor(reverse);
        Object pool = new Object();
        var retries = established(pool, 4);
        boolean[] checked = new boolean[4];
        for (int i = 1; i <= 8; i++) {
            int tick = 5 * i;
            int node = retries.due(tick);
            check(node > 0 && node <= 3 && !checked[node], "timer did not rotate");
            checked[node] = true;
            if (i % 3 == 0) checked = new boolean[4];
            retries.selected(node, tick);
            retries.schedule(node, tick, tick + 5, 0, pool, 1);
            retries.clear(node, false);
        }
        check(retries.poolReturned(42, pool) == 1, "busy checks consumed the oldest turn");

        retries = established(pool, 4);
        int node = retries.due(5);
        retries.selected(node, 5);
        retries.clear(node, true);
        retries.accepted(pool, 5);
        retries.schedule(node, 5, 10, 0, pool, 1);
        check(retries.poolReturned(43, pool) == 2, "a paid probe reclaimed its old position");
        var waiters = new JitFlowQueue();
        waiters.add(0, 1);
        waiters.add(1, 2);
        waiters.add(2, 3);
        check(waiters.pollProvider() == 2 && waiters.pollProvider() == 1, "priority turns");
        check(waiters.probe() == 0 && waiters.isEmpty(), "last waiting node not detached");
        waiters.add(3, 1);
        waiters.add(4, 2);
        check(waiters.pollProvider() == 4, "old FIFO debt leaked into an empty queue");
        System.out.println("JitRetryServiceTest PASS");
    }

    private static JitRetryQueue established(Object token, int count) {
        var q = new JitRetryQueue();
        for (int i = 0; i < count; i++) q.schedule(i, 0, 5, 0, token, 1);
        check(q.poolReturned(41, token) == 0, "missing release");
        q.selected(0, 1);
        q.clear(0, true);
        q.accepted(token, 1);
        return q;
    }

    private static void reactor(boolean reverse) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var steps = new ArrayList<PlanStep>();
        var hosts = new LinkedHashMap<String, Provider>();
        int volume = 24, delay = 18;
        for (int i = 0; i < 2; i++) {
            String branch = (reverse ? "RL" : "LR").substring(i, i + 1);
            String a = "feed" + branch, b = "finish" + branch;
            recipes.put(a, new GraphRecipe<>(a, a, List.of(new GraphRecipe.Slot<>("raw" + branch, 1)),
                    Map.of(branch, 1L)));
            recipes.put(b, new GraphRecipe<>(b, b, List.of(new GraphRecipe.Slot<>(branch, 1)), Map.of(b, 1L)));
            steps.add(new PlanStep.Batch(a, volume));
            steps.add(new PlanStep.Batch(b, volume));
            hosts.put(a, new Provider("reactor", delay));
            hosts.put(b, new Provider(b, 2 * delay));
        }
        recipes.put("join", new GraphRecipe<>("join", "join",
                List.of(new GraphRecipe.Slot<>("finishL", volume), new GraphRecipe.Slot<>("finishR", volume)),
                Map.of("out", 1L)));
        steps.add(new PlanStep.Batch("join", 1));
        hosts.put("join", new Provider("assembly", 1));
        var plan = new GraphPlan<>("out", 1, false, new PlanStep.Sequence(steps), recipes,
                Map.of("rawL", (long) volume, "rawR", (long) volume),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        PlanVerifier.verifyRuntimeInventory(plan);
        var host = new JitMachineSimulation(plan, Backend.JIT_GRAPH, hosts);
        var result = host.run(16, 4000, -1, false, Costs.ZERO, Pump.OFF, 2);
        check(result.refunds().isEmpty() && result.dispatches() == 4 * volume + 1, "invalid settlement");
        // The last reactor job still needs one finishing operation and assembly.
        // Alternating grants attain the bound. Allow a full finishing cycle of slack.
        int bound = 2 * volume * delay + 2 * delay + 1;
        check(result.ticks() >= bound && result.ticks() <= bound + 2 * delay,
                "one private machine starved, ticks=" + result.ticks());
    }

    private static void check(boolean ok, String reason) {
        if (!ok) throw new AssertionError(reason);
    }
}
