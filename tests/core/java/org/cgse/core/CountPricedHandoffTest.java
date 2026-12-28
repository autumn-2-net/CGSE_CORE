// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.BitSet;
import java.util.LinkedHashMap;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** A carrier block can advance long before it offers any physical counts. */
public final class CountPricedHandoffTest {

    public static void main(String[] args) {
        for (int groups : new int[]{3, 4}) for (int stock : new int[]{24, 72}) {
            run(groups, stock, false, 4096, false);
            run(groups, stock, true, 16, false);
        }
        run(3, 72, true, 16, true);
    }

    private static void run(int groups, int stock, boolean reflected, int grant, boolean cancel) {
        // Every group may be split over three destinations. Equal sharing
        // is feasible by divisibility. No split is supplied to either solver.
        int n = groups * 3;
        var lower = new BigInteger[n];
        var upper = new BigInteger[n];
        Arrays.fill(lower, ZERO);
        Arrays.fill(upper, valueOf(stock));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int g = 0; g < groups; g++) {
            var cap = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < 3; j++) cap.put(3 * g + j, ONE);
            rows.add(new ExactLinearProgram.Constraint(cap, valueOf(stock)));
        }
        for (int j = 0; j < 3; j++) {
            var use = new LinkedHashMap<Integer, BigInteger>();
            for (int g = 0; g < groups; g++) use.put(3 * g + j, valueOf(-1L - g));
            rows.add(new ExactLinearProgram.Constraint(use, valueOf(-stock * groups * (groups + 1L) / 6)));
        }
        var stop = new AtomicBoolean();
        var budget = new PlanningBudget(0, 262144, 8L << 20, stop::get, System::nanoTime);
        var signs = new BitSet();
        signs.set(0, n);
        try (var views = CountModelViews.create(rows, lower, upper, budget);
             var search = new CountViewSearch(views, budget)) {
            if (!search.startPricedSearch(null, reflected ? signs : null)) throw new AssertionError("No table");
            long before = budget.searchWork();
            while (!search.step()) {}
            // Both startup and preparation must be paid just once. Two
            // independently rounded counters can differ by one unit.
            if (Math.abs(budget.searchWork() - before - search.work()) > 1) throw new AssertionError("Accounting");
            if (cancel && search.counts() == null) stop.set(true);
            // An entire ordinary grant is ample for initial service on
            // this family. Count preparation and restoration in that cost.
            long window = CountPortfolioPolicy.MAX_QUANTUM;
            while (search.counts() == null && budget.searchWork() < window) {
                if (search.infeasible() || !search.retained()) throw new AssertionError("Lost frontier");
                long old = budget.searchWork();
                search.resume(grant);
                while (!search.step()) {}
                if (budget.searchWork() == old && search.counts() == null)
                    throw new AssertionError("Repeated empty visit");
            }
            BigInteger[] point = search.counts();
            if (stop.get() || point == null || budget.searchWork() > window || search.infeasible())
                throw new AssertionError("Opening service exhausted at " + budget.searchWork());
            for (int i = 0; i < n; i++)
                if (point[i].signum() < 0 || point[i].compareTo(upper[i]) > 0)
                    throw new AssertionError("Outside original box");
            for (var row : rows) {
                BigInteger used = ZERO;
                for (var term : row.terms().entrySet())
                    used = used.add(term.getValue().multiply(point[term.getKey()]));
                if (!used.equals(row.upper())) throw new AssertionError("Original balance");
            }
        } catch (CancellationException e) {
            if (!cancel || !stop.get()) throw e;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Unreleased table or partition");
        }
    }
}
