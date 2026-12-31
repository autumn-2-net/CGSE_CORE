// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.atomic.AtomicInteger;

/** Declining a workspace larger than the request can free an input for a viable sibling. */
public final class TaskGroupWorkspaceTest {
    public static void main(String[] args) {
        for (boolean global : new boolean[]{false, true})
            for (boolean retry : new boolean[]{false, true})
                for (boolean reverse : new boolean[]{false, true}) run(global, retry, reverse);
    }

    private static void run(boolean global, boolean retry, boolean reverse) {
        var pool = new PlanningMemory(global ? 1024 : 4096);
        var budget = new PlanningBudget(0, 8, global ? 4096 : 1024, () -> false, System::nanoTime).memory(pool);
        long required = budget.availableBytes() + 1;
        var releases = new AtomicInteger();
        var blocked = new AtomicInteger();
        var attempts = new AtomicInteger();
        try (var group = new TaskGroup(budget, budget)) {
            var payload = group.<Integer>topic();
            group.add("source", cursor -> {
                if (!cursor.offer(payload, 576, () -> 1, ignored -> releases.incrementAndGet()))
                    throw new AssertionError("Fixture failed to reserve input");
                return TaskState.FINISHED;
            }).writes(payload);
            TaskGroup.Task impossible = cursor -> {
                if (blocked.incrementAndGet() != 1 || cursor.poll(payload) == null)
                    throw new AssertionError("Repeated or empty blocked visit");
                return retry ? cursor.retry(payload, required) : cursor.awaitSpace(required);
            };
            TaskGroup.Task feasible = cursor -> {
                if (attempts.incrementAndGet() > 2) throw new AssertionError("Repeated empty retry");
                if (!budget.tryReserveSpare(512)) return cursor.awaitSpace(512);
                try {
                    if (releases.get() != 1) throw new AssertionError("Early workspace reuse");
                    budget.check();
                    return TaskState.FINISHED;
                } finally { budget.release(512); }
            };
            if (reverse) group.add("feasible", feasible);
            group.add("impossible", impossible).reads(payload);
            if (!reverse) group.add("feasible", feasible);
            int visits = 0;
            while (group.step() != TaskState.FINISHED)
                if (++visits > 5) throw new AssertionError("Stalled workspace wait");
            if (attempts.get() != 2 || blocked.get() != 1 || releases.get() != 1 ||
                    budget.searchWork() != 1 || budget.reservedBytes() != 0 || pool.used() != 0 || budget.peakBytes() > 1024)
                throw new AssertionError("Dropped feasible sibling, retry=" + retry + " reverse=" + reverse +
                        " attempts=" + attempts + " releases=" + releases + " work=" + budget.searchWork());
        } finally { budget.closeMemory(); }
    }
}
