// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Arrays;

/** Equal synthetic events must stay equal when one reporter changes units. */
public final class PortfolioScaleProbe {
    private static final int SIZE = 12;
    private static final int WORK = 20_000_000;

    public static void main(String[] args) {
        var expected = run("equal_units", false, false);
        if (!Arrays.equals(expected, run("one_arm_1000x_units", true, false)) ||
                !Arrays.equals(expected, run("same_observations_normalized", true, true)))
            throw new AssertionError("Scaled observation changed the schedule");
    }

    private static int[] run(String name, boolean scaled, boolean normalize) {
        var b = new PlanningBudget(0, WORK, () -> false);
        var queue = new AnytimeQueue(b);
        for (int i = 0; i < SIZE; i++) queue.add(i, 100, 0);
        var work = new long[SIZE];
        var visits = new int[SIZE];
        var trajectory = new int[(WORK + 4095) / 4096];
        for (int t = 0; t < trajectory.length; t++) {
            var ticket = queue.select();
            int id = (int) ticket.key();
            try (var turn = ticket.begin()) {
                // A synthetic operation reports one event per 4096 units, or at final completion.
                long cost = Math.min(4096, b.remainingWork());
                b.charge(cost);
                int scale = scaled && id == 0 ? 1000 : 1;
                int observations = normalize ? 1 : scale;
                for (int j = 0; j < observations; j++) turn.progress();
                work[id] += cost;
                visits[id]++;
                trajectory[t] = id;
            }
        }
        var stats = Arrays.stream(work).summaryStatistics();
        if (stats.getCount() != SIZE || stats.getMax() - stats.getMin() > 4096 ||
                stats.getSum() != WORK || b.searchWork() != WORK)
            throw new AssertionError("Unfair or unbilled service");
        System.out.println("{\"case\":\"" + name + "\",\"work\":" + Arrays.toString(work) +
                ",\"selections\":" + Arrays.toString(visits) + "}");
        return trajectory;
    }
}
