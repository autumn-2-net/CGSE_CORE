// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.ArrayList;
import java.util.Deque;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Raw paid service, not the number of slices, determines the next lane. Each supplier pays a fixed number of real SCANs. */
public final class CountWorkMigrationTest {
    static Object field(Object owner, String name) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f.get(owner);
    }

    static long inject(IntegerCountBranch<String> branch, int scans) {
        var b = branch.budget;
        var mark = b.threadTicks();
        branch.run(List.of(), List.of(), List.of(), null, () -> {
            b.operations(PlanningBudget.Operation.SCAN, 0, scans);
            return true;
        });
        long received = b.threadTicks() - mark;
        if (received != 4L * scans) throw new AssertionError("stop hook did not isolate the paid visit");
        return received;
    }

    @SuppressWarnings("unchecked")
    static boolean sample(int[] regular, int[] delayed) throws Exception {
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, () -> 0L, true);
        var rule = new GraphRecipe<>("r", "r", List.of(new GraphRecipe.Slot<>("A", 1)), Map.of("T", 1L));
        boolean match;
        try (var owner = new IntegerCountSearch<>(new GraphCompiler<>(List.of(rule)), "T", 1, Map.of("A", 1L),
                Map.of(), Set.of(), Set.of(), false, true, b, 0L, null, false)) {
            var pending = (Deque<IntegerCountBranch<String>>) field(owner, "pending");
            var first = pending.removeFirst();
            var wave = new ArrayList<IntegerCountBranch<String>>();
            long normal = 0, deferred = 0;
            for (int kind = 0; kind < 2; ++kind) {
                for (int scans : kind == 0 ? regular : delayed) {
                    var branch = wave.isEmpty() ? first : new IntegerCountBranch<>(first.model, first.execution,
                            first.target, first.amount, first.stock, first.seeds, first.external, first.preserve,
                            first.force, b, first.started, List.of());
                    branch.deferredVisit = kind == 1;
                    wave.add(branch);
                    if (kind == 0) normal += inject(branch, scans);
                    else deferred += inject(branch, scans);
                }
            }
            var merge = IntegerCountSearch.class.getDeclaredMethod("merge", List.class, boolean.class);
            merge.setAccessible(true);
            merge.invoke(owner, wave, true);
            long total = (long) field(owner, "work");
            if (total != PlanningBudget.units(normal + deferred)) throw new AssertionError("coordinator ledger");
            var take = IntegerCountSearch.class.getDeclaredMethod("take", int.class, int.class);
            take.setAccessible(true);
            var chosen = ((List<IntegerCountBranch<String>>) take.invoke(owner, 1, 4)).get(0);
            boolean expected = deferred <= normal;
            match = chosen.deferredVisit == expected;
            System.out.printf("normal=%d/%d branches deferred=%d/%d branches total=%d expectedDelayed=%s actualDelayed=%s%n",
                    normal, regular.length, deferred, delayed.length, total, expected, chosen.deferredVisit);
            chosen.close();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("lifetime");
        return match;
    }

    public static void main(String[] args) throws Exception {
        int mismatch = 0;
        if (!sample(new int[]{2}, new int[]{8})) mismatch++;
        if (!sample(new int[]{2}, new int[]{2, 2, 2, 2})) mismatch++;
        if (!sample(new int[]{15}, new int[]{8})) mismatch++;
        if (!sample(new int[]{5, 5, 5}, new int[]{8})) mismatch++;
        if (!sample(new int[]{24}, new int[]{8})) mismatch++;
        if (!sample(new int[]{24}, new int[]{2, 2, 2, 2})) mismatch++;
        if (mismatch != 0) throw new AssertionError("continuation service mismatch " + mismatch + "/6");
    }
}
