// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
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

    private static Field field(Object owner, String name) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Object get(Object owner, String name) throws Exception {
        return field(owner, name).get(owner);
    }

    // Use a controlled LP reply. No dependency on pivot tie breaking or the
    // choice of the first two portfolio engines before the integer-LP visit.
    private static void miss(CountViewSearch search, View view, BigInteger[] point, long limit) throws Exception {
        var method = CountViewSearch.class.getDeclaredMethod("retainLpProposal", View.class, Domains.class,
                BigInteger[].class, long.class);
        method.setAccessible(true);
        boolean candidate = (boolean) method.invoke(search, view, new Domains(LOWER, UPPER, 0), point, limit);
        check(!candidate && search.counts() == null && !search.infeasible(), "unverified point escaped");
    }

    private static void schedule(CountViewSearch search) throws Exception {
        var method = CountViewSearch.class.getDeclaredMethod("addIntegerJump");
        method.setAccessible(true);
        check((boolean) method.invoke(search), "jump unavailable");
        field(search, "until").setLong(search, 100_000);
    }

    private static View swapped(View original, Semantics semantics) {
        return new View("permutation", List.of(
                new Constraint(Map.of(1, TWO.negate(), 0, ONE), valueOf(-5)),
                new Constraint(Map.of(1, ONE, 0, TWO.negate()), TWO)), LOWER, UPPER, original.shape(),
                v -> new BigInteger[]{v[1], v[0]}, semantics, null);
    }

    private record Cost(long budget, long charged, long peak, List<BigInteger> result) {}

    private static Cost trial(boolean foreign, boolean tightened, ExecutorService worker) throws Exception {
        var b = new PlanningBudget(0, 200_000, 4L << 20, () -> false, System::nanoTime);
        try (var models = CountModelViews.create(ROWS, LOWER, UPPER, b);
             var search = new CountViewSearch(models, b)) {
            var view = models.original();
            var other = swapped(view, Semantics.EQUIVALENT);
            var result = models.restoreAndCheck(other, new BigInteger[]{ONE, valueOf(4)});
            check(Arrays.equals(result, new BigInteger[]{valueOf(4), ONE}), "inverse lost");
            check(models.restoreAndCheck(swapped(view, Semantics.HINT), result) == null, "invalid original accepted");
            BigInteger[] hint = {null, TWO};
            long before = b.reservedBytes();
            miss(search, foreign ? other : view, hint, 100);
            hint[1] = valueOf(5);
            check(b.reservedBytes() > before && get(search, "jumpStart") != null, "unbilled start");
            if (tightened) check(models.publishBounds(view, new BigInteger[]{valueOf(3), ZERO}, UPPER),
                    "new fact not accepted");
            schedule(search);
            int calls = 0;
            while (true) {
                check(++calls < 500, "lost local progress");
                boolean done = worker == null || (calls & 1) == 0 ? search.step() : worker.submit(search::step).get();
                if (calls == 1) {
                    check(get(search, "jumpStart") == null, "transferred point retained");
                    var jump = get(get(search, "active"), "jump");
                    var start = (BigInteger[]) get(jump, "values");
                    check(start[1].equals(foreign ? ZERO : TWO), "foreign or mutated vector");
                    check(start[0].equals(tightened ? valueOf(3) : ZERO), "stale bound or missing column");
                }
                if (done) break;
            }
            var found = search.counts();
            check(found != null && !search.infeasible(), "no repaired witness");
            HistoricalCountAssertions.verify(ROWS, LOWER, UPPER, found);
            return new Cost(b.searchWork(), search.work(), b.peakBytes(), List.copyOf(Arrays.asList(found)));
        } finally { check(b.reservedBytes() == 0, "retained memory"); }
    }

    private static void refusalAndProof() throws Exception {
        for (long memory : new long[]{1800, 4L << 20}) {
            var b = new PlanningBudget(0, 200_000, memory, () -> false, System::nanoTime);
            try (var models = CountModelViews.create(ROWS, LOWER, UPPER, b);
                 var search = new CountViewSearch(models, b)) {
                long before = b.reservedBytes();
                for (var sem : Semantics.values()) if (sem != Semantics.EQUIVALENT)
                    miss(search, swapped(models.original(), sem), new BigInteger[]{ONE, ONE}, 100);
                miss(search, models.original(), new BigInteger[]{ONE, TWO}, 1);
                miss(search, models.original(), new BigInteger[]{ONE, valueOf(7)}, 100);
                check(get(search, "jumpStart") == null && b.reservedBytes() == before, "unusable start retained");
                miss(search, models.original(), new BigInteger[]{ONE, TWO}, 100);
                check((get(search, "jumpStart") == null) == (memory == 1800), "workspace admission");
                search.mode(CountPortfolioPolicy.Mode.PROOF);
                check(get(search, "jumpStart") == null && b.reservedBytes() == before, "proof-only budget held");
                check(!search.infeasible(), "miss became proof");
            }
            check(b.reservedBytes() == 0, "proof-only workspace");
        }
    }

    private static void interruption(boolean cancel) throws Exception {
        var stopped = new AtomicBoolean();
        var b = new PlanningBudget(0, 200_000, 4L << 20, stopped::get, System::nanoTime);
        var rows = List.of(new Constraint(Map.of(0, TWO.negate(), 1, ONE), valueOf(-20)));
        try (var models = CountModelViews.create(rows, LOWER, UPPER, b);
             var search = new CountViewSearch(models, b)) {
            miss(search, models.original(), new BigInteger[]{ONE, TWO}, 100);
            schedule(search);
            if (cancel) {
                stopped.set(true);
                try { search.step(); throw new AssertionError("cancel ignored"); }
                catch (CancellationException expected) {}
            } else {
                field(search, "until").setLong(search, 100);
                while (!search.step()) {}
            }
            check(!search.infeasible() && search.counts() == null, "interruption became conclusion");
        } finally { check(b.reservedBytes() == 0, "interruption leaked"); }
    }

    public static void main(String[] args) throws Exception {
        var worker = Executors.newSingleThreadExecutor();
        try {
            for (int i = 0; i < 4; i++) {
                var direct = trial((i & 1) != 0, (i & 2) != 0, null);
                var split = trial((i & 1) != 0, (i & 2) != 0, worker);
                check(direct.equals(split), "migration changed billing " + direct + " " + split);
            }
            refusalAndProof();
            interruption(false);
            interruption(true);
        } finally { worker.shutdownNow(); }
        System.out.println("CountJumpStartTest PASS");
    }

    private static void check(boolean ok, String why) {
        if (!ok) throw new AssertionError(why);
    }
}
