// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.management.ManagementFactory;
import java.util.*;

/**
 * Cold quantity analysis of one ring or many independent reversible
 * pairs. All components conserve one token per transition. The only
 * opening token is k0 and the delivery target is always its successor.
 * OPEN means that the pass did not prove a deficit, not a SAT decision.
 */
public final class ConservationScale {
    private static final long MEMORY = 16L << 20;

    public static void main(String[] args) {
        System.out.println("round\tn\tgroup\tlimit\tamount\tverdict\twork\tpeak\tns\tcpu\tallocated");
        for (int i = 0; i < 5; i++) run(64, 64, 2, -1);
        for (int round = 0; round < 3; round++)
            for (int size : new int[]{128, 512, 2048, 4096})
                for (int group : new int[]{size, 2})
                    for (int demand : new int[]{1, 2}) run(size, group, demand, round);
    }

    private static void run(int n, int group, int demand, int round) {
        var recipes = new ArrayList<GraphRecipe<String>>();
        for (int i = 0; i < n; i++) {
            int j = (i + 1) % group == 0 ? i + 1 - group : i + 1;
            recipes.add(new GraphRecipe<>("r" + i, "r" + i,
                    List.of(new GraphRecipe.Slot<>("k" + i, 1)), Map.of("k" + j, 1L)));
        }
        var compiler = new GraphCompiler<>(recipes);
        var budget = new PlanningBudget(0, 60_000_000, MEMORY, () -> false, System::nanoTime);
        var bean = ManagementFactory.getThreadMXBean();
        boolean timed = bean.isCurrentThreadCpuTimeSupported() && bean.isThreadCpuTimeEnabled();
        var allocations = bean instanceof com.sun.management.ThreadMXBean ext &&
                ext.isThreadAllocatedMemorySupported() && ext.isThreadAllocatedMemoryEnabled() ? ext : null;
        long bytes = allocations == null ? 0 : allocations.getCurrentThreadAllocatedBytes();
        long cpu = timed ? bean.getCurrentThreadCpuTime() : 0;
        long started = System.nanoTime();
        String verdict;
        try (var pass = new ConservationAnalysis<>(compiler, "k1", demand,
                Map.of("k0", 1L), Set.of(), Map.of(), Set.of(), budget)) {
            while (!pass.step()) {}
            if (demand == 1 && pass.blocked()) throw new AssertionError("Rejected executable first step");
            verdict = pass.blocked() ? "BLOCKED" : "OPEN";
        } catch (PlanningBudget.Exhausted limit) {
            verdict = "LIMIT";
        }
        long elapsed = System.nanoTime() - started;
        if (budget.reservedBytes() != 0) throw new AssertionError("Conservation workspace leaked");
        if (round >= 0) System.out.printf("%d\t%d\t%d\t%d\t%d\t%s\t%d\t%d\t%d\t%d\t%d%n",
                round, n, group, MEMORY, demand, verdict, budget.searchWork(), budget.peakBytes(), elapsed,
                timed ? bean.getCurrentThreadCpuTime() - cpu : -1,
                allocations == null ? -1 : allocations.getCurrentThreadAllocatedBytes() - bytes);
    }
}
