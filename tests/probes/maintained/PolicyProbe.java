// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.util.Arrays;
import java.util.List;

/** PolicyProbe-6dc003dbdb87. Test the old numeric policy only in its archived simulator.
 * Production gives the previous progress event priority between equally served cursors. */
public final class PolicyProbe {
    private static final int[] START = {100, 10, 30};

    private static void reference() {
        var policy = new CountPortfolioScalePolicy();
        var arms = List.of(policy.add(START[0]), policy.add(START[1]), policy.add(START[2]));
        long[] work = new long[3];
        int[] last = {-1, -1, -1};
        for (int i = 0; i < 120; i++) {
            var arm = policy.select();
            int id = arms.indexOf(arm);
            policy.selected(arm);
            long q = policy.quantum(arm, 1_000_000);
            if (q < 4096 || q > 32768 || last[id] >= 0 && i - last[id] > 7)
                throw new AssertionError("Reference quota or starvation");
            last[id] = i;
            work[id] += q;
            policy.feedback(arm, q, id == 1 ? q / 32 : 0);
        }
        if (work[1] <= work[0] + work[2]) throw new AssertionError("No reference gain");
        double previous = arms.get(1).reward;
        policy.feedback(arms.get(1), 32768, 0);
        if (arms.get(1).reward >= previous) throw new AssertionError("No reference decay");
        for (var arm : arms) arm.retired = true;
        if (policy.select() != null) throw new AssertionError("Retired arm selected");
    }

    public static void main(String[] args) {
        reference();
        var b = new PlanningBudget(0, 1_000_000, () -> false);
        var queue = new AnytimeQueue(b);
        var tickets = new AnytimeQueue.Ticket[3];
        for (int i = 0; i < START.length; i++) tickets[i] = queue.add(i, START[i], 0);
        long[] work = new long[3];
        int[] last = {-1, -1, -1};
        int maxWait = 0;
        // Repeat the same 120 turns, then transfer productivity to arm 2.
        for (int t = 0; t < 124; t++) {
            var next = queue.select();
            int id = (int) next.key();
            if (last[id] >= 0) maxWait = Math.max(maxWait, t - last[id]);
            last[id] = t;
            long least = Math.min(work[0], Math.min(work[1], work[2]));
            if (work[id] != least || t >= 3 && t <= 120 && work[1] == least && id != 1 ||
                    t == 123 && id != 2)
                throw new AssertionError("Stale feedback or unfair turn " + t);
            try (var turn = next.begin()) {
                b.charge(4096);
                work[id] += 4096;
                if (id == (t < 120 ? 1 : 2)) turn.progress();
                if (!turn.yielded()) throw new AssertionError("A peer was waiting for service");
            }
        }
        if (maxWait > 7 || Arrays.stream(work).sum() != b.searchWork())
            throw new AssertionError("Starvation or double charge");
        for (var ticket : tickets) ticket.finish();
        if (queue.select() != null) throw new AssertionError("Retired ticket selected");
        System.out.println("PASS queue work=" + Arrays.toString(work) + " max wait=" + maxWait);
    }
}
