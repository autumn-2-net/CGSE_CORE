// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.CountModelViews.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** An LP rounding miss is a private starting vector for one already admitted jump. */
public final class CountJumpStartTest {
    private static final BigInteger[] LOWER = { ZERO, ZERO };
    private static final BigInteger[] UPPER = { valueOf(6), valueOf(6) };
    private static final List<Constraint> ROWS = List.of(
            new Constraint(Map.of(0, TWO.negate(), 1, ONE), valueOf(-5)),
            new Constraint(Map.of(0, ONE, 1, TWO.negate()), TWO));

    private static View swapped(View original, Semantics semantics) {
        return new View("permutation", List.of(
                new Constraint(Map.of(1, TWO.negate(), 0, ONE), valueOf(-5)),
                new Constraint(Map.of(1, ONE, 0, TWO.negate()), TWO)), LOWER, UPPER, original.shape(),
                v -> new BigInteger[]{v[1], v[0]}, semantics, null);
    }

    private record Cost(long budget, long reserved, long peak, List<BigInteger> result) {}

    private static Cost trial(boolean foreign, boolean tightened, ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0, 200_000, 4L << 20, () -> false, System::nanoTime);
        try (var models = CountModelViews.create(ROWS, LOWER, UPPER, b)) {
            var view = models.original();
            var other = swapped(view, Semantics.EQUIVALENT);
            var result = models.restoreAndCheck(other, new BigInteger[]{ONE, valueOf(4)});
            check(Arrays.equals(result, new BigInteger[]{valueOf(4), ONE}), "inverse lost");
            check(models.restoreAndCheck(swapped(view, Semantics.HINT), result) == null, "invalid original accepted");
            if (tightened) check(models.publishBounds(view, new BigInteger[]{valueOf(3), ZERO}, UPPER),
                    "new fact not accepted");
            var domains = models.domains(view);
            var point = foreign ? result : new BigInteger[]{ZERO, TWO};
            long before = b.reservedBytes();
            try (var jump = new CountJump(ROWS, domains.lower(), domains.upper(), b, point)) {
                check(b.reservedBytes() > before, "unbilled start");
                Arrays.fill(point, BigInteger.TEN);
                int calls = 0;
                while (true) {
                    boolean done = worker == null || (++calls & 1) == 0 ? jump.step() : worker.submit(jump::step).get();
                    if (done) break;
                }
                var found = jump.counts();
                check(found != null, "no repaired witness");
                HistoricalCountAssertions.verify(ROWS, domains.lower(), domains.upper(), found);
                return new Cost(b.searchWork(), b.reservedBytes(), b.peakBytes(), List.copyOf(Arrays.asList(found)));
            }
        } finally { check(b.reservedBytes() == 0, "retained memory"); }
    }

    private static void interruption(boolean cancel) {
        var stopped = new AtomicBoolean();
        var b = new PlanningBudget(0, 200_000, cancel ? 4L << 20 : 1800, stopped::get, System::nanoTime);
        try (var jump = new CountJump(ROWS, LOWER, UPPER, b, new BigInteger[]{ONE, TWO})) {
            if (cancel) {
                stopped.set(true);
                try { jump.step(); throw new AssertionError("cancel ignored"); }
                catch (CancellationException expected) {}
            } else check(jump.step(), "low memory activated jump");
            check(jump.counts() == null, "interruption became conclusion");
        } finally { check(b.reservedBytes() == 0, "interruption leaked"); }
    }

    private static void reuseActiveWalk() {
        var budget = new PlanningBudget(0, 200_000, () -> false);
        var cold = new CountJump(ROWS, LOWER, UPPER, budget, null);
        try (cold; var warm = new CountJump(ROWS, LOWER, UPPER, budget, new BigInteger[]{ONE, TWO})) {
            check(!cold.step(), "fixture must have an unfinished walk");
            check(cold.ownsStart(ROWS, LOWER.clone(), UPPER.clone()), "lost original start on resume");
            check(!warm.ownsStart(ROWS, LOWER, UPPER), "an LP start displaced the cold walk");
            check(!cold.ownsStart(ROWS, new BigInteger[]{ONE, ZERO}, UPPER), "changed lower");
            check(!cold.ownsStart(ROWS, LOWER, new BigInteger[]{TWO, TWO}), "changed upper");
            check(!cold.ownsStart(List.of(ROWS.get(1), ROWS.get(0)), LOWER, UPPER), "changed row order");
        }
        check(!cold.ownsStart(ROWS, LOWER, UPPER), "retired walk claimed the next visit");
        check(budget.reservedBytes() == 0, "jump reuse leaked memory");
    }

    public static void main(String[] args) throws Exception {
        reuseActiveWalk();
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 4; i++) {
                var direct = trial((i & 1) != 0, (i & 2) != 0, null);
                var split = trial((i & 1) != 0, (i & 2) != 0, worker);
                check(direct.equals(split), "migration changed billing " + direct + " " + split);
            }
            interruption(false);
            interruption(true);
        } finally { worker.shutdownNow(); }
        System.out.println("CountJumpStartTest PASS");
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
