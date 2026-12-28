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

/** A binding missing material cannot consume a shared machine release. */
public final class JitUnspentReleaseTest {
    private static void check(boolean ok) {
        if (!ok) throw new AssertionError();
    }

    private static JitRetryQueue pending(Object pool) {
        var retries = new JitRetryQueue();
        retries.schedule(1, 0, 5, 0, pool, 1);
        retries.schedule(2, 0, 5, 0, pool, 1);
        retries.schedule(3, 0, 5, 0, pool, 1);
        return retries;
    }

    private static void release() {
        Object pool = new Object();
        var queue = pending(pool);
        check(queue.poolReturned(42, pool) == 1);
        queue.selected(1, 1);
        check(queue.nextOnReleasedPool(1) == 2 && queue.passRelease(1, 3) < 0);
        check(queue.passRelease(1, 2) == 2 && !queue.probing(1));
        check(queue.probing(2) && queue.nextDue() == 5 && queue.passRelease(1, 2) < 0);
        queue.selected(2, 1);
        queue.accepted(pool, 1);
        check(queue.passRelease(2, 3) < 0 && queue.afterGrant(1) < 0);
        queue.clear(2, true);
        check(queue.due(4) < 0 && queue.due(5) == 3 && queue.due(5) < 0);

        queue = pending(pool);
        check(queue.poolReturned(42, pool, true) == 1);
        queue.selected(1, 1);
        check(queue.passRelease(1, 2) < 0 && queue.nextDue() == 5);

        queue = pending(pool);
        check(queue.poolReturned(42, pool) == 1);
        queue.selected(1, 1);
        check(queue.promoteNext(1) == 2);
        check(queue.passRelease(1, 3) < 0 && queue.passRelease(2, 3) < 0);

        queue = pending(pool);
        check(queue.poolReturned(42, pool) == 1);
        queue.selected(1, 1);
        queue.schedule(4, 1, 6, 0, pool, 1);
        check(queue.passRelease(1, 2) < 0 && queue.nextDue() == 6);
        queue.clear(1, false);
        check(queue.due(5) < 0 && queue.due(6) == 2);

        queue = pending(pool);
        check(queue.poolReturned(42, pool) == 1);
        queue.selected(1, 5);
        check(queue.passRelease(1, 2) < 0 && queue.due(5) == 2);

        queue = pending(pool);
        check(queue.poolReturned(42, pool) == 1);
        queue.accepted(pool, 1);
        queue.selected(1, 1);
        check(queue.passRelease(1, 2) < 0);
    }

    private static void shared(int light, int delay, int resume) {
        var recipes = new LinkedHashMap<String, GraphRecipe<String>>();
        var providers = new LinkedHashMap<String, Provider>();
        var steps = new ArrayList<PlanStep>();
        long ore = 0;
        for (int i = 0; i < 8; ++i) {
            int debit = light == i ? 1 : 6;
            ore += 4L * debit;
            String id = "route" + i;
            recipes.put(id, new GraphRecipe<>(id, id, List.of(new GraphRecipe.Slot<>("blend", debit)), Map.of("finish", 1L)));
            providers.put(id, new Provider("one", delay));
            steps.add(new PlanStep.Batch(id, 4));
        }
        recipes.put("feed", new GraphRecipe<>("feed", "feed", List.of(new GraphRecipe.Slot<>("ore", 1)), Map.of("blend", 1L)));
        providers.put("feed", new Provider("one", 1));
        steps.add(0, new PlanStep.Batch("feed", ore));
        var plan = new GraphPlan<>("finish", 32, false, new PlanStep.Sequence(steps), recipes, Map.of("ore", ore),
                Map.of(), Map.of(), GraphPlan.Result.FEASIBLE, 0, 0);
        PlanVerifier.verify(plan);
        var sim = new JitMachineSimulation(plan, Backend.JIT_GRAPH, providers);
        var result = sim.run(4, 2048, resume, false, Costs.ZERO, JitMachineSimulation.Pump.AFTER, 2);
        var machine = result.machines().get("one");
        long occupied = ore + 32L * delay;
        check(machine.peak() == 1 && machine.busy() == occupied);
        check(result.dispatches() == ore + 32 && result.refunds().isEmpty());
        // The source is always eligible until all the material has
        // been sent. A reload can lose the current transient hint once.
        long slack = resume < 0 ? 0 : GraphJobRuntime.PROVIDER_RETRY_TICKS;
        if (result.ticks() > occupied + slack)
            throw new AssertionError("Lost shared wake " + result.ticks() + " / " + occupied);
    }

    public static void main(String[] args) {
        release();
        for (int light : new int[]{0, 7})
            for (int delay : new int[]{1, 8})
                for (int resume : new int[]{-1, 2, 11}) shared(light, delay, resume);
        System.out.println("JitUnspentReleaseTest PASS");
    }
}
