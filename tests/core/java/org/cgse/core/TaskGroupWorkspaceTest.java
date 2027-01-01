// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.concurrent.atomic.AtomicInteger;

/** A blocked reader may pin an input needed by a viable sibling. */
public final class TaskGroupWorkspaceTest {
    private enum Wait { OVERSIZED, LATEST_CLOSED, QUEUED }

    public static void main(String[] args) {
        for (boolean global : new boolean[]{false, true})
            for (boolean retry : new boolean[]{false, true})
                for (boolean reverse : new boolean[]{false, true})
                    for (var wait : Wait.values()) run(global, retry, reverse, wait);
        replacement();
    }

    private static void run(boolean global, boolean retry, boolean reverse, Wait wait) {
        var pool = new PlanningMemory(global ? 1024 : 4096);
        var budget = new PlanningBudget(0, 8, global ? 4096 : 1024, () -> false, System::nanoTime).memory(pool);
        long required = wait == Wait.OVERSIZED ? budget.availableBytes() + 1 : 512;
        int messages = wait == Wait.QUEUED ? 2 : 1;
        var releases = new AtomicInteger();
        var blocked = new AtomicInteger();
        var attempts = new AtomicInteger();
        try (var group = new TaskGroup(budget, budget)) {
            var payload = wait == Wait.LATEST_CLOSED ? group.<Integer>latest() : group.<Integer>topic();
            group.add("source", cursor -> {
                // Two messages together can block a request even when each
                // of them alone leaves enough space.
                for (int i = 0; i < messages; i++)
                    if (!cursor.offer(payload, messages == 1 ? 576 : 224, () -> 1, ignored -> releases.incrementAndGet()))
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
                    if (releases.get() != messages) throw new AssertionError("Early workspace reuse");
                    budget.charge(1);
                    return TaskState.FINISHED;
                } finally { budget.release(512); }
            };
            if (reverse) group.add("feasible", feasible);
            group.add("impossible", impossible).reads(payload);
            if (!reverse) group.add("feasible", feasible);
            int visits = 0;
            while (group.step() != TaskState.FINISHED)
                if (++visits > 5) throw new AssertionError("Stalled workspace wait");
            if (attempts.get() != 2 || blocked.get() != 1 || releases.get() != messages ||
                    budget.searchWork() != 1 || budget.reservedBytes() != 0 || pool.used() != 0 || budget.peakBytes() > 1024)
                throw new AssertionError("Dropped feasible sibling, wait=" + wait + " retry=" + retry + " reverse=" + reverse +
                        " attempts=" + attempts + " releases=" + releases + " work=" + budget.searchWork());
        } finally { budget.closeMemory(); }
    }

    // A live writer can replace a pending latest message without waking
    // its reader. The second message leaves room for the same request.
    private static void replacement() {
        var budget = new PlanningBudget(0, 8, 1024, () -> false, System::nanoTime);
        var releases = new AtomicInteger();
        var writes = new AtomicInteger();
        try (var group = new TaskGroup(budget, budget)) {
            var latest = group.<Integer>latest();
            var blocker = group.<Integer>topic();
            group.add("writer", cursor -> {
                if (writes.incrementAndGet() == 1) {
                    if (!cursor.offer(latest, 576, () -> 1, ignored -> releases.incrementAndGet()) ||
                            !cursor.offer(blocker, 80, () -> 0, ignored -> releases.incrementAndGet()))
                        throw new AssertionError("Missing initial messages");
                    return cursor.awaitSpace(64 + cursor.envelope(latest));
                }
                if (!cursor.offer(latest, 64, () -> 2, ignored -> releases.incrementAndGet()))
                    throw new AssertionError("Retired replaceable input");
                return TaskState.FINISHED;
            }).writes(latest, blocker);
            group.add("reader", cursor -> {
                if (cursor.poll(latest).value() == 1) return cursor.retry(latest, 512);
                if (releases.get() != 2 || !budget.tryReserveSpare(512))
                    throw new AssertionError("Did not release superseded input");
                try { budget.charge(1); }
                finally { budget.release(512); }
                return TaskState.FINISHED;
            }).reads(latest);
            group.add("blocker", cursor -> {
                cursor.poll(blocker);
                return cursor.awaitSpace(1025);
            }).reads(blocker);
            int visits = 0;
            while (group.step() != TaskState.FINISHED)
                if (++visits > 6) throw new AssertionError("Stalled replacement");
        }
        if (writes.get() != 2 || releases.get() != 3 || budget.searchWork() != 1 || budget.reservedBytes() != 0)
            throw new AssertionError("Lost latest-message retry");
    }
}
