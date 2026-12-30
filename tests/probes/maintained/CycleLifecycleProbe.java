// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from CycleLifecycleProbe-c2de3c6b1be1. The untouched source is in probes/java.

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Summing the two rows implies x4 >= x0 + x3 = 56, but x4 <= 34. */
public final class CycleLifecycleProbe {
    private static final List<Constraint> ROWS = List.of(
            new Constraint(Map.of(0, ONE, 1, ONE.negate(), 2, ONE, 3, ONE), ZERO),
            new Constraint(Map.of(1, ONE, 2, ONE.negate(), 4, ONE.negate()), ZERO));

    private static BigInteger[] low() {
        return new BigInteger[]{valueOf(54), ZERO, ZERO, TWO, ZERO};
    }

    private static BigInteger[] high() {
        return new BigInteger[]{valueOf(54), null, null, TWO, valueOf(34)};
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static void search(PlanningBudget b) {
        try (var solver = new CountLcg(ROWS, low(), high(), b, true)) {
            solver.shareRows();
            while (!solver.step()) {}
            check(solver.counts() == null, "impossible witness");
        }
    }

    private static void replay(CountLcg search) {
        check(search.infeasible() && search.counts() == null, "sum contradiction missed");
        check(search.certificate() != null
                && CountProof.verify(search.certificate(), 1_000_000) == CountProof.Verdict.VERIFIED,
                "invalid cycle certificate");
    }

    private static void transfer(boolean journal) {
        var b = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        if (journal) b.proofJournal(new CountProof.Journal(4L << 20));
        try (var models = CountModelViews.create(ROWS, low(), high(), b);
                var source = new CountLcg(ROWS, low(), high(), b, true)) {
            source.shareRows();
            while (!source.step()) {}
            replay(source);
            check(!source.sharedRows().isEmpty(), "missing derived cycle row");
            models.publishCuts(models.original(), source.sharedRows(), 0, source);
            int version = models.cutVersion();
            check(version > 0, "missing certified row");
            models.publishCuts(models.original(), source.sharedRows(), 0, source);
            check(models.cutVersion() == version, "duplicate row retained");
            try (var destination = new CountLcg(ROWS, low(), high(), b, journal)) {
                int imported = models.importCuts(models.original(), 0, destination, destination);
                if (!journal) check(imported > 0, "certified row not delivered");
                check(models.importCuts(models.original(), version, destination, destination) == 0,
                        "stale row delivered twice");
                while (!destination.step()) {}
                check(destination.infeasible() && destination.counts() == null, "destination missed contradiction");
                if (journal) replay(destination);
            }
        }
        check(b.reservedBytes() == 0, "sharing leak");
    }

    public static void main(String[] args) {
        int cancelled = 0;
        for (int cap = 1; cap <= 180; cap++) {
            int[] counter = {0};
            int limit = cap;
            var b = new PlanningBudget(0, 500_000, 64L << 20, () -> ++counter[0] > limit, System::nanoTime);
            try {
                search(b);
            } catch (CancellationException expected) {
                cancelled++;
            }
            check(b.reservedBytes() == 0, "cancellation leak at " + cap);
        }
        check(cancelled > 0, "no cancellation");
        for (long bytes : new long[]{1, 4096, 8192, 16384, 32768, 65536, 262144, 1048576}) {
            var b = new PlanningBudget(0, 200_000, bytes, () -> false, System::nanoTime);
            try {
                search(b);
            } catch (PlanningBudget.Exhausted expected) {
                check(expected.limit() == PlanningBudget.Limit.MEMORY_LIMIT, "wrong limit at " + bytes);
            }
            check(b.reservedBytes() == 0 && b.peakBytes() <= bytes, "memory limit " + bytes);
        }
        transfer(false);
        transfer(true);
        System.out.printf("Cycle lifecycle cancelled=%d/180 memory=8 transfers=2%n", cancelled);
    }
}
