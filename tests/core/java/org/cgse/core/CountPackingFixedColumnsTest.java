// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Declared constants may be large. The original domain and the first exact visit must survive. */
public final class CountPackingFixedColumnsTest {
    private static final int N = 1025;
    private static final BigInteger FIXED = ONE.shiftLeft(80).add(ONE);

    private static CountModelViews open(PlanningBudget budget, int free, boolean impossible) {
        var lower = new BigInteger[N];
        Arrays.fill(lower, ZERO);
        lower[N - 1] = FIXED;
        var upper = lower.clone();
        Arrays.fill(upper, 0, free, ONE);
        var capacity = new Constraint(Map.of(0, TWO, 1, valueOf(3), 2, ONE, N - 1, valueOf(37)),
                FIXED.multiply(valueOf(37)).add(valueOf(4)));
        var demand = new Constraint(Map.of(0, valueOf(-3), 1, valueOf(-5), 2, valueOf(-2), N - 1, valueOf(-19)),
                FIXED.multiply(valueOf(-19)).subtract(valueOf(impossible ? 10 : 7)));
        return CountModelViews.create(List.of(capacity, demand), lower, upper, budget);
    }

    private static void verify(BigInteger[] x) {
        // The only way to achieve profit seven with cost at most four is b+c.
        if (x == null || x.length != N || !x[N - 1].equals(FIXED)) throw new AssertionError("Lost constant");
        for (int i = 0; i < N - 1; i++)
            if (!x[i].equals(i == 1 || i == 2 ? ONE : ZERO)) throw new AssertionError("Wrong assignment");
    }

    private static void direct() {
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 1_048_576, 2L << 20, stop::get, System::nanoTime);
        try (var owner = open(budget, 3, false)) {
            var view = owner.original();
            var scope = new CountModelViews.Domains(view.lower(), view.upper(), 0);
            long owned = budget.reservedBytes();
            stop.set(true);
            try {
                CountPackingStructure.create(view, scope, budget);
                throw new AssertionError("Ignored cancellation");
            } catch (CancellationException expected) {}
            stop.set(false);
            if (budget.reservedBytes() != owned) throw new AssertionError("Cancelled setup leaked");
            var s = owner.packingStructure(view);
            if (s == null || s.columns.length != 3 || s.rhs[0] != 4 || s.target != 7)
                throw new AssertionError("Wrong projected box");
            if (!s.explain(new double[] {1}).row().terms().containsKey(N - 1))
                throw new AssertionError("Shared explanation lost a fixed premise");
            try (var core = CountPackingCore.create(s, budget, 1)) {
                while (true) {
                    while (!core.step()) {}
                    if (!core.paused()) break;
                    long before = budget.searchWork();
                    if (!core.step() || budget.searchWork() != before) throw new AssertionError("Moved while paused");
                    core.resume(1);
                }
                verify(owner.restoreAndCheck(view, core.counts()));
            }
            // Paying for fixed-column substitution no longer crosses an
            // unrelated threshold between analysis and its first pivot.
            var middle = new PlanningBudget(0, 524288, 1L << 20, () -> false, System::nanoTime);
            try (var core = CountPackingCore.create(view, scope, middle, Long.MAX_VALUE)) {
                if (core == null) throw new AssertionError("Affordable projection not admitted");
                while (!core.step()) {}
                verify(core.counts());
            }
            if (middle.reservedBytes() != 0) throw new AssertionError("Projection leaked");
            for (long memory : new long[] {1, 1L << 20}) {
                var small = new PlanningBudget(0, memory == 1 ? 1_048_576 : 1, memory, () -> false, System::nanoTime);
                try (var refused = CountPackingStructure.create(view, scope, small)) {
                    if (refused != null) throw new AssertionError("Unfunded projection");
            } catch (PlanningBudget.Exhausted ex) {
                if (memory == 1 || ex.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw ex;
            }
                if (small.reservedBytes() != 0) throw new AssertionError("Refusal leaked");
            }
        }
        try (var owner = open(budget, 513, false)) {
            var s = owner.packingStructure(owner.original());
            if (s == null || s.columns.length != 513) throw new AssertionError("Lost active coordinates");
            try (var core = CountPackingCore.create(s, budget, 1_048_576)) {
                while (!core.step()) {}
                verify(owner.restoreAndCheck(owner.original(), core.counts()));
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Structure retained");
    }

    private static void portfolio(boolean impossible) {
        // In the negative case the first LCG workspace just fits, but would
        // be displaced by a second owner. In the positive case it cannot fit.
        long bytes = impossible ? CountLcg.workspaceBytes(N, 2, 8) + 64L * N : 256L << 10;
        var budget = new PlanningBudget(0, 1_048_576, bytes, () -> false, System::nanoTime);
        try (var owner = open(budget, 3, impossible); var search = new CountViewSearch(owner, budget)) {
            owner.compileLight();
            if (!impossible) {
                search.mode(CountPortfolioPolicy.Mode.PROOF);
                search.resume();
                while (!search.step()) {}
                if (search.infeasible() || search.counts() != null) throw new AssertionError("Proof scope");
                search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
            }
                if (search.counts() == null && !search.infeasible()) CountFrontierChecks.finish(search, budget, 4096);
            if (search.infeasible() != impossible) throw new AssertionError("Lost original conclusion");
            if (!impossible) verify(search.counts());
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Search retained");
    }

    public static void main(String[] args) {
        direct();
        portfolio(false);
        portfolio(true);
        System.out.println("Projected packing, original constants, cancellation and first proof visits passed");
    }
}
