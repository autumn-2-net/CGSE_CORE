// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;

/** A failed optional reservation must not permanently discard a witness path. */
public final class CountEqualityPressureTest {
    private static final int N = 160;
    private final List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
    private final BigInteger[] lower = new BigInteger[N], upper = new BigInteger[N];

    private CountEqualityPressureTest() {
        Arrays.fill(lower, ZERO);
        Arrays.fill(upper, valueOf(3));
        for (int i = 1; i <= 4; i++)
            rows.addAll(CountEqualitySupportTest.pair(Map.of(0, ONE, i, ONE), TWO));
        for (int i = 0; i < N; i++)
            rows.addAll(CountEqualitySupportTest.pair(Map.of(i, ONE, (i + 1) % N, TWO,
                    (i + 7) % N, valueOf(3), (i + 19) % N, valueOf(5)), valueOf(11)));
    }

    public static void main(String[] args) {
        var sample = new CountEqualityPressureTest();
        sample.reserve();
        sample.retry(false);
        Collections.reverse(sample.rows);
        sample.retry(false);
        sample.retry(true);
        System.out.println("Equality recovery after memory pressure and cancellation passed");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 524288, 16L << 20, () -> false, System::nanoTime);
    }

    private void reserve() {
        var b = budget();
        long terms = rows.stream().mapToLong(r -> r.terms().size()).sum();
        // The propagator fits exactly. Its private LCG index cannot fit.
        long held = b.availableBytes() - CountEqualitySupport.workspaceBytes(N, rows.size(), terms);
        check(b.tryReserve(held), "Unable to create pressure");
        int[] refused = {0};
        var denied = CountSupportedSearch.create(rows, lower, upper, b, false, () -> refused[0]++);
        check(denied == null && refused[0] == 1 && b.reservedBytes() == held, "Partial setup retained");
        // Real allocation can reclaim parked storage not counted as immediately available.
        var previous = b.parked(shortage -> { b.release(held); return true; });
        try (var admitted = CountSupportedSearch.create(rows, lower, upper, b, true, () -> refused[0]++)) {
            check(admitted != null && refused[0] == 1, "Reclaimable workspace not tried");
        } finally {
            b.parked(previous);
        }
        check(b.reservedBytes() == 0, "Leaked private index");
    }

    private void retry(boolean cancel) {
        var b = budget();
        try (var views = CountModelViews.create(rows, lower, upper, b);
             var search = new CountViewSearch(views, b)) {
            views.compileLight();
            long held = b.availableBytes() - 65536;
            check(b.tryReserve(held), "Unable to reserve temporary pressure");
            try {
                drain(search);
                check(search.counts() == null && !search.resumable(4096), "Unexpected result under pressure");
            } finally {
                b.release(held);
            }
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            long ticks = b.threadTicks();
            check(!search.resumable(4096), "Private search offered in proof mode");
            check(b.threadTicks() == ticks, "Proof-only observation spent work");
            search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            // Leaving proof mode itself can index a newly eligible binary arm.
            ticks = b.threadTicks();
            b.proofJournal(new CountProof.Journal(1L << 20));
            // A proof-aware sibling may have room to resume too. Check
            // the private owner itself and the price of polling the group.
            check(CountSupportedSearch.create(rows, lower, upper, b, true, null) == null,
                    "Private support entered the proof journal");
            search.resumable(4096);
            b.proofJournal(null);
            check(search.resumable(4096) && search.resumable(4096), "No opportunity after relief");
            check(b.threadTicks() == ticks, "Observing an opportunity must not spend work");
            if (cancel) {
                b.cancel();
                try {
                    drain(search);
                    throw new AssertionError("Cancellation ignored");
                } catch (CancellationException expected) {
                    check(search.counts() == null && !search.infeasible(), "Cancellation became a result");
                }
            } else {
                drain(search);
                var x = search.counts();
                check(x != null && x.length == N, "Lost all-ones witness");
                for (var v : x) check(v.signum() >= 0 && v.compareTo(valueOf(3)) <= 0, "Outside domain");
                for (var row : rows) {
                    BigInteger total = ZERO;
                    for (var t : row.terms().entrySet())
                        total = total.add(t.getValue().multiply(x[t.getKey()]));
                    check(total.compareTo(row.upper()) <= 0, "Invalid witness");
                }
            }
        }
        check(b.reservedBytes() == 0, "Leaked search state");
    }

    private static void drain(CountViewSearch search) {
        for (int i = 0; i < 1024; i++) {
            search.resume(4096);
            while (!search.step()) {}
            check(!search.infeasible(), "False proof on planted witness");
            if (search.counts() != null || !search.resumable(4096)) return;
        }
        throw new AssertionError("Unproductive wakeup");
    }

    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}
