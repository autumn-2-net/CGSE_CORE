// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.util.Arrays;
import java.util.SplittableRandom;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Verify whole-word joins, the full signed output row and ownership across yields. */
public final class CountPackingConsensusTest {
    private static final long MEMORY = 8L << 20, GRANT = 2_000_000;

    private static void check(boolean value, String why) {
        if (!value) throw new AssertionError(why);
    }

    private record Box(long[][] a, long[] b, long[] c, long demand, double[] z, int[] order, long[][] parents) {
        long available(boolean[] use) {
            long[] left = b.clone();
            long sum = 0;
            for (int j = 0; j < c.length; j++) if (use[j]) {
                for (int r = 0; r < a.length; r++)
                    check((left[r] -= a[r][j]) >= 0, "overdraft");
                sum = Math.addExact(sum, c[j]);
            }
            return sum;
        }

        CountPackingConsensus create(PlanningBudget ledger) {
            int[] incidence = new int[c.length];
            for (long[] parent : parents)
                for (int j = 0; j < c.length; j++)
                    if ((parent[j >>> 6] & (1L << j)) != 0) incidence[order[j]]++;
            return CountPackingConsensus.create(a, b, c, demand, z, 512, parents.length,
                    incidence, ledger);
        }
    }

    // Every partial packing uses about half of the core and at most one
    // secondary source. All core decisions are mandatory to reach demand.
    // A feasible lift has every lookup bit set, including bit number 63.
    private static Box make(int core, long scale, boolean positive) {
        int n = core + 6, d = Math.min(core - 1, 10);
        var rng = new SplittableRandom(461069L * core);
        long[] c = new long[n], b = new long[d];
        long[][] a = new long[d][n], parents = new long[64][1];
        int[] order = new int[n];
        long demand = scale;
        Arrays.setAll(order, j -> n - j - 1);
        for (int j = 0; j < n; j++) {
            c[j] = scale * (j < core ? rng.nextLong(900, 1500) : 1);
            if (j < core) demand += c[j];
            for (int r = 0; r < d; r++) a[r][j] = scale * rng.nextLong(0, 1301);
        }
        for (int r = 0; r < d; r++) {
            for (int j = 0; j < core; j++) b[r] += a[r][j];
            b[r] += Arrays.stream(a[r], core, n).max().orElseThrow();
        }
        if (!positive) {
            a[d - 1] = c.clone();
            b[d - 1] = demand - 1;
        }
        double[] z = new double[d + 1];
        Arrays.fill(z, 1. / (100_000L * scale));
        var fixture = new Box(a, b, c, demand, z, order, parents);
        for (int i = 0; i < parents.length; i++) {
            boolean[] use = new boolean[n];
            for (int k = 0; k < n; k++) {
                int j = order[k];
                if (j < core ? (i + j) % 2 == 0 : (i & 7) == j - core) {
                    use[j] = true;
                    parents[i][0] |= 1L << k;
                }
            }
            check(fixture.available(use) < demand, "parent already sufficient");
        }
        return fixture;
    }

    private enum Run { ORDINARY, MIGRATE, PRESSURE, INTERRUPT, EMPTY }
    private record Bill(long ticks, long peak, String assignment) {}

    private static Bill test(Box x, boolean positive, Run mode, ExecutorService other) throws Exception {
        var ledger = new PlanningBudget(0, GRANT, MEMORY, () -> false, System::nanoTime);
        long squeeze = 0;
        String bits = "";
        check(ledger.tryReserve(MEMORY - 1), "initial pressure");
        check(x.create(ledger) == null, "overcommit");
        ledger.release(MEMORY - 1);
        try (var q = x.create(ledger)) {
            check(q != null, "admission");
            if (mode == Run.PRESSURE) {
                squeeze = MEMORY - ledger.reservedBytes() - 1;
                check(ledger.tryReserve(squeeze), "pressure");
            }
            int calls = 0;
            for (;;) {
                long mark = ledger.searchWork();
                if (mode == Run.EMPTY) {
                    CountPackingChecks.exhaust(ledger, q::advance);
                    check(q.result() == null, "exhausted trial produced a result");
                    break;
                }
                boolean done = mode == Run.MIGRATE && (++calls & 1) != 0
                        ? other.submit(() -> q.advance()).get() : q.advance();
                long spent = ledger.searchWork() - mark;
                check(ledger.searchWork() <= GRANT, "Exceeded global budget");
                if (done) {
                    boolean expected = positive && (mode == Run.ORDINARY || mode == Run.MIGRATE);
                    boolean[] y = q.result();
                    check((y != null) == expected, "claim");
                    if (expected) {
                        check(x.available(y) >= x.demand, "delivery");
                        bits = Arrays.toString(y);
                    }
                    check(q.advance() && y == q.result(), "consumed result");
                    break;
                }
                check(spent > 0, "empty yield");
                if (mode == Run.INTERRUPT) {
                    ledger.cancel();
                    try {
                        q.advance();
                        throw new AssertionError("ignored cancellation");
                    } catch (CancellationException expected) {
                        check(q.result() == null, "cancelled result");
                        break;
                    }
                }
            }
        }
        ledger.release(squeeze);
        check(ledger.reservedBytes() == 0, "leak");
        return new Bill(ledger.searchWork(), ledger.peakBytes(), bits);
    }

    public static void main(String[] args) throws Exception {
        var other = Executors.newSingleThreadExecutor();
        try {
            for (int k = 6; k <= 15; k++) for (long scale : new long[] { 1, 1L << 34 }) {
                for (boolean positive : new boolean[] { true, false }) {
                    Box b = make(k, scale, positive);
                    var serial = test(b, positive, Run.ORDINARY, other);
                    check(serial.equals(test(b, positive, Run.MIGRATE, other)), "migration changed receipt");
                    test(b, positive, Run.PRESSURE, other);
                    test(b, positive, Run.INTERRUPT, other);
                    test(b, positive, Run.EMPTY, other);
                }
            }
        } finally {
            other.shutdownNow();
        }
        System.out.println("CountPackingConsensusTest OK");
    }
}
