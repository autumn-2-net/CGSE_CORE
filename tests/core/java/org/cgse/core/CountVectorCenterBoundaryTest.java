// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;

/** A busy sibling can exhaust the request between two active projection rows. */
public final class CountVectorCenterBoundaryTest {
    private static final int N = 128;
    private static final long CAP = 32768;
    private static final BigInteger[] LOW = new BigInteger[N], HIGH = new BigInteger[N];
    private static final List<ExactLinearProgram.Constraint> ROWS;
    static {
        // Two incompatible planes. Each visit must first scan N terms and
        // then project all N. No arithmetic hint can be an accepted point.
        var up = new TreeMap<Integer, BigInteger>();
        var down = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < N; i++) {
            up.put(i, ONE);
            down.put(i, ONE.negate());
            LOW[i] = ZERO;
            HIGH[i] = TWO;
        }
        ROWS = List.of(new ExactLinearProgram.Constraint(up, ZERO),
                new ExactLinearProgram.Constraint(down, valueOf(-2 * N)));
    }

    private static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
    }

    private static CountVectorNeighborhood open(PlanningBudget b) {
        return CountVectorNeighborhood.centered(ROWS, LOW, HIGH, b);
    }

    private static void check(boolean condition) {
        if (!condition) throw new AssertionError();
    }

    private static void interrupted(long bytes, int tail) {
        var b = budget(CAP, bytes);
        try (var p = open(b)) {
            check(p != null && !p.step() && !p.step());
            if (tail < 0) b.cancel();
            else b.charge(b.remainingWork() - tail);
            long before = b.searchWork();
            long service = p.work();
            try {
                p.step();
                throw new AssertionError("Expected interruption");
            } catch (CancellationException stop) {
                check(tail < 0 && b.searchWork() == before && p.work() == service);
            } catch (PlanningBudget.Exhausted stop) {
                check(tail >= 0 && stop.limit() == PlanningBudget.Limit.SEARCH_LIMIT);
                check(b.searchWork() == CAP + 1 && p.work() - service == tail + 1);
            }
            check(p.counts() == null);
            p.close();
            check(b.reservedBytes() == 0 && p.step());
        }
        check(b.reservedBytes() == 0);
    }

    public static void main(String[] args) {
        var base = budget(CAP, 4L << 20);
        long held;
        try (var p = open(base)) {
            check(p != null);
            held = base.reservedBytes();
            while (!p.step()) {}
            check(p.counts() == null && base.peakBytes() <= 4L << 20);
        }
        check(base.reservedBytes() == 0);
        var smaller = budget(CAP - 1, held);
        try (var p = open(smaller)) {
            check(p != null);
            while (!p.step()) {}
            check(p.counts() == null && smaller.peakBytes() <= held);
        }
        check(smaller.reservedBytes() == 0);
        var denied = budget(CAP, held - 1);
        try (var p = open(denied)) {
            check(p == null && denied.reservedBytes() == 0);
        }
        for (int tail : new int[] {-1, 0, 1, 2, N, N + 1, N + 2, 2 * N}) interrupted(held, tail);
    }
}
