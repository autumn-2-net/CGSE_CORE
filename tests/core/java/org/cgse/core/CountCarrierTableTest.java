// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** Original-coordinate check, forced endpoint, price scope, and early candidate handoff. */
public final class CountCarrierTableTest {
    private static final BigInteger[] LOW = { ZERO, ZERO, ZERO, ZERO, ZERO, ONE };
    private static final BigInteger[] HIGH = { TWO, TWO, TWO, TWO, TWO, ONE };
    private static final BigInteger[] EXPECT = { ONE, ONE, ONE, ONE, ZERO, ONE };

    private static Constraint row(long upper, int... pairs) {
        Map<Integer, BigInteger> terms = new LinkedHashMap<>();
        for (int i = 0; i < pairs.length; i += 2) terms.put(pairs[i], valueOf(pairs[i + 1]));
        return new Constraint(terms, valueOf(upper));
    }

    private static List<Constraint> rows(int capacity) {
        // After substituting x5=1 the first four constraints have multipliers
        // 2, 3, 1, 1. Their weighted sum requires x4 <= capacity - 5.
        return List.of(row(0, 0, -1, 1, -1, 5, 2), row(0, 2, -1, 3, -1, 5, 2),
                row(capacity, 0, 2, 2, 3, 4, 1), row(5, 1, 2, 3, 3), row(1, 0, 1, 4, -1),
                row(-1, 5, -1), row(1, 5, 1));
    }

    private static void require(boolean ok) {
        if (!ok) throw new AssertionError("Count carrier contract");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 524288, 524288, 8192, 32L << 20, () -> false, System::nanoTime);
    }

    private static void checkPrices() {
        var b = budget();
        var prices = new BigInteger[] { TWO, valueOf(3), ONE, ONE, ZERO, ZERO, ZERO };
        for (int capacity : new int[] { 4, 5, 6 }) {
            long[] memory = { 0 };
            try {
                var check = new CountCarrierPrices.Check(rows(capacity), LOW, HIGH, prices, n -> {
                    b.reserve(n);
                    memory[0] += n;
                });
                while (!check.step(b)) {}
                var result = check.result();
                if (capacity > 5) require(result == null);
                else {
                    require(result.contradiction() == (capacity < 5));
                    for (int i = 0; i < prices.length; i++)
                        require(result.tight(i) == (capacity == 5 && i < 4));
                }
            } finally {
                b.release(memory[0]);
            }
        }
        require(b.reservedBytes() == 0);
    }

    private static void handoff(int capacity) {
        var b = budget();
        var model = rows(capacity);
        try (var views = CountModelViews.create(model, LOW, HIGH, b); var search = new CountViewSearch(views, b)) {
            require(search.startPricedSearch(null));
            while (!search.step()) {
                require(search.counts() == null && !search.infeasible());
            }
            require(!search.infeasible());
            if (capacity == 5) {
                require(Arrays.equals(EXPECT, search.counts()));
                var origin = search.candidateOrigin();
                require(origin != null);
                search.feedback(origin, CountViewSearch.CandidateOutcome.REJECTED, 1);
            } else require(search.counts() == null);
            // A rejected physical candidate or a failed pricing trial must leave
            // the count domain available for the ordinary proving algorithms.
            require(search.resumable(b.remainingWork()));
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            search.resume(32768);
            while (!search.step()) {}
            if (capacity == 5) require(!search.infeasible());
        } finally {
            require(b.reservedBytes() == 0);
        }
    }

    private static void scope() {
        var b = budget();
        var stale = new ArrayList<>(rows(5));
        stale.add(row(0, 0, 1)); // A deliberately unpropagated active unary row.
        try (var search = CountCarrierProjection.create(stale, LOW, HIGH, b, 1)) {
            do {
                if (search.paused()) search.resume(1);
                while (!search.step()) {}
            } while (search.paused());
            require(search.counts() == null);
        }
        try (var views = CountModelViews.create(rows(5), LOW, HIGH, b); var search = new CountViewSearch(views, b)) {
            search.mode(CountPortfolioPolicy.Mode.PROOF);
            require(!search.startPricedSearch(null));
        }
        require(b.reservedBytes() == 0);
    }

    private static void physical() {
        var b = budget();
        var result = CountModelReplay.solve("main-counts", rows(5), LOW, HIGH, b, b.remainingWork());
        require(!result.infeasible() && Arrays.equals(EXPECT, result.counts()));
        require(b.reservedBytes() == 0);
    }

    private static long migrate(ExecutorService executor) throws Exception {
        var b = budget();
        try (var arm = CountCarrierProjection.create(rows(5), LOW, HIGH, b, 1)) {
            int visits = 0;
            while (true) {
                if (arm.paused()) arm.resume(1);
                while (!arm.step()) {}
                if (!arm.paused()) break;
                // The next step can run anywhere. Unrelated work between
                // steps belongs to this request but not to the table arm.
                b.charge(1);
                if (executor != null && (++visits & 1) != 0) executor.submit(() -> {
                    b.charge(5);
                    arm.resume(1);
                    while (!arm.step()) {}
                }).get();
                if (!arm.paused()) break;
            }
            require(Arrays.equals(arm.counts(), EXPECT));
            return arm.work();
        } finally {
            require(b.reservedBytes() == 0);
        }
    }

    private static void interruption() throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            require(migrate(null) == migrate(worker));
        } finally {
            worker.shutdownNow();
        }
        var b = budget();
        try (var arm = CountCarrierProjection.create(rows(5), LOW, HIGH, b, 1)) {
            while (!arm.step()) {}
            b.cancel();
            try {
                arm.resume(1);
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {
                require(arm.counts() == null);
            }
        }
        require(b.reservedBytes() == 0);
        var small = new PlanningBudget(0, 16384, 4096, () -> false, System::nanoTime);
        try (var arm = CountCarrierProjection.create(rows(5), LOW, HIGH, small, 16384)) {
            require(arm != null);
            while (!arm.step()) {}
            require(!arm.paused() && arm.counts() == null);
        }
        require(small.reservedBytes() == 0);
    }

    public static void main(String[] args) throws Exception {
        interruption();
        checkPrices();
        scope();
        physical();
        handoff(5);
        handoff(4);
        System.out.println("Priced table contracts passed");
    }
}
