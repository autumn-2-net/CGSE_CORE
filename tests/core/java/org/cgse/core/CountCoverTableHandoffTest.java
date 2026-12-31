// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;

import static java.math.BigInteger.*;

/** Exercise the real structural entry, including model admission, pricing,
 * disagreements, undo and independent verification of the original rows. */
public final class CountCoverTableHandoffTest {
    private record Model(int size, List<ExactLinearProgram.Constraint> rows, boolean feasible) {}

    private static Model pairs(int n) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var cost = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) cost.put(i, ONE);
        rows.add(new ExactLinearProgram.Constraint(cost, valueOf(n / 2)));
        for (int i = 0; i < n; i += 2) rows.add(new ExactLinearProgram.Constraint(
                Map.of(i, ONE.negate(), i + 1, ONE.negate()), ONE.negate()));
        return new Model(n, rows, true);
    }

    private static Model conflict(boolean both) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, TWO, 2, ONE, 3, TWO), valueOf(3)));
        for (int i : List.of(0, 2)) rows.add(new ExactLinearProgram.Constraint(
                Map.of(i, ONE.negate(), i + 1, ONE.negate()), both ? TWO.negate() : ONE.negate()));
        if (!both) {
            // The independent minimizers choose 0 and 2. Positive rows
            // force a real branch with a long incidence list.
            for (int i = 0; i < 1024; i++)
                rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, 2, ONE), ONE));
            rows.add(new ExactLinearProgram.Constraint(Map.of(2, ONE), ZERO));
        }
        return new Model(4, rows, !both);
    }

    private enum Stop { NONE, CANCEL, LIMIT, DEADLINE }
    private record Result(List<BigInteger> witness, long ticks) {}

    private static Result run(Model model, int grant, Stop stop, long ticks) {
        var current = new AtomicReference<PlanningBudget>();
        long limit = stop == Stop.LIMIT ? PlanningBudget.units(ticks) - 1 : 10_000_000;
        var b = new PlanningBudget(1, limit, 1, 2048, 64L << 20, () -> false,
                () -> stop == Stop.DEADLINE && current.get() != null &&
                        current.get().threadTicks() >= ticks ? 10_000_000L : 0L);
        current.set(b);
        var route = new AnytimeQueue.Route(new AnytimeQueue(b).add("cover"), null);
        BigInteger[] low = new BigInteger[model.size], high = new BigInteger[model.size];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        try (var search = CountStructureSearch.repair(CountAlgorithm.COVER_SEARCH, model.rows, low, high, b)) {
            while (true) {
                long mark = b.threadTicks();
                if (stop == Stop.CANCEL && mark > ticks / 2) b.cancel();
                check(search.counts() == null && !search.infeasible(), "partial cover result");
                boolean done;
                try (var turn = route.enter(grant * PlanningBudget.WORK_SCALE)) { done = search.step(); }
                if (stop == Stop.NONE)
                    check(b.threadTicks() - mark < (grant + 1L) * PlanningBudget.WORK_SCALE, "unsliced table");
                if (done) break;
            }
            check(stop == Stop.NONE || stop == Stop.DEADLINE, "ignored stop");
            check(search.infeasible() != model.feasible && (search.counts() != null) == model.feasible, "wrong verdict");
            if (model.feasible) HistoricalCountAssertions.verify(model.rows, low, high, search.counts());
            return new Result(model.feasible ? List.of(search.counts()) : List.of(), b.threadTicks());
        } catch (CancellationException expected) {
            check(stop == Stop.CANCEL, "unexpected cancellation");
            return null;
        } catch (PlanningBudget.Exhausted expected) {
            check(stop == Stop.LIMIT && expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "lost result");
            return null;
        } finally {
            check(b.reservedBytes() == 0, "table leak");
        }
    }

    public static void main(String[] args) {
        for (var model : List.of(pairs(2048), conflict(false), conflict(true))) {
            Result whole = run(model, 4096, Stop.NONE, 0);
            check(whole.equals(run(model, 1, Stop.NONE, 0)), "price, witness or verdict changed across grants");
            check(run(model, 1, Stop.CANCEL, whole.ticks) == null, "cancel");
            check(run(model, 1, Stop.LIMIT, whole.ticks) == null, "limit");
            if (!model.feasible)
                check(whole.equals(run(model, 1, Stop.DEADLINE, whole.ticks)), "lost completed root price");
        }
        System.out.println("CountCoverTableHandoffTest: PASS");
    }

    private static void check(boolean value, String message) {
        if (!value) throw new AssertionError(message);
    }
}
