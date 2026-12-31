// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** The parent remains funded in both arms. Only the child sees a different cache. */
public final class ExactParentBudgetTest {
    private record Cost(long paid, long access, long work) {}

    public static void main(String[] args) {
        preserveParkedFrontier();
        for (int n : new int[]{4, 8, 16}) {
            var cold = missedExtension(n, false, 1_000_000);
            var miss = missedExtension(n, true, cold.work());
            if (cold.paid() <= 0 || cold.paid() != miss.paid() || miss.access() <= cold.access())
                throw new AssertionError("unaffordable parent cost " + cold + " / " + miss);
        }
    }

    private static void preserveParkedFrontier() {
        var rows = List.of(new Constraint(Map.of(0, ONE), TWO));
        long table = ExactLinearProgram.denseBytes(1, 1);
        var b = new PlanningBudget(0, 10_000, table + 768, () -> false, System::nanoTime);
        b.reserve(768);
        var prior = b.parked(shortage -> {
            throw new AssertionError("optional factor requested " + shortage + " parked bytes");
        });
        try (var lp = new ExactLinearProgram(1, rows, new BigInteger[]{ONE}, b)) {
            while (!lp.step()) {}
            if (lp.result() != ExactLinearProgram.Result.OPTIMAL || !lp.point()[0].equals(ExactRational.of(TWO)))
                throw new AssertionError("lost uncached optimum");
        } finally {
            b.parked(prior);
            b.release(768);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked pivot factor");
    }

    private static Cost missedExtension(int n, boolean offered, long work) {
        long bytes = 2 * ExactLinearProgram.denseBytes(n, n);
        var b = new PlanningBudget(0, work, 1_000_000, 0, bytes, () -> false, System::nanoTime);
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) rows.add(new Constraint(Map.of(i, ONE), TEN));
        var cost = new BigInteger[n];
        Arrays.fill(cost, ONE);
        try (var parent = new ExactLinearProgram(n, rows, cost, b, null, true)) {
            while (!parent.step()) {}
            try (var basis = parent.takeBasis()) {
                if (basis == null || basis.table == null) throw new AssertionError("no dense basis");
                // The tighter last row implies the old one. The augmented table
                // would exceed the cap by one row. A cold table fits exactly.
                rows.set(n - 1, new Constraint(Map.of(n - 1, ONE), TWO));
                long start = b.threadTicks(), served = b.serviceTicks();
                try (var child = new ExactLinearProgram(n, rows, cost, b, offered ? basis : null, true)) {
                    CountFrontierChecks.finish(b, 1, child::step);
                    if (child.hot() || child.result() != ExactLinearProgram.Result.OPTIMAL ||
                            !child.point()[n - 1].equals(ExactRational.of(TWO)) || b.cachePreparationWork() != 0)
                        throw new AssertionError("failed child or stale parent");
                    long paid = b.threadTicks() - start;
                    return new Cost(paid, b.serviceTicks() - served - paid, b.searchWork());
                }
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leaked parent or scratch");
        }
    }
}
