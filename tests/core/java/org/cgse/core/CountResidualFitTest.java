// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

/** A numerical start can suggest a point, never a feasibility proof. */
public final class CountResidualFitTest {
    public static void main(String[] args) {
        var random = new Random(3848671);
        for (int n : new int[]{12, 24, 48}) {
            var low = new BigInteger[n];
            var high = new BigInteger[n];
            var planted = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                low[i] = BigInteger.valueOf(-i);
                high[i] = low[i].add(BigInteger.valueOf(31));
                planted[i] = low[i].add(BigInteger.valueOf(random.nextInt(32)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            // The last column is empty. The diagonal, the common slack
            // and the remaining columns must still be estimated together.
            for (int t = 0; t < 4; t++) for (int i = 0; i < n - 1; i++) {
                int j = (i + 1 + random.nextInt(n - 2)) % (n - 1);
                var a = BigInteger.valueOf(t % 2 == 0 ? 13 : -13);
                var b = BigInteger.valueOf(1 + random.nextInt(4));
                var rhs = planted[i].multiply(a).add(planted[j].multiply(b)).add(BigInteger.valueOf(1 + random.nextInt(3)));
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, a, j, b), rhs));
            }
            for (int order = 0; order < 3; order++) {
                Collections.shuffle(rows, random);
                BigInteger[] full = solve(rows, low, high, 250_000);
                BigInteger[] sliced = solve(rows, low, high, 1024);
                check(full != null && Arrays.equals(full, sliced), "lost fit across a yield");
                for (int i = 0; i < n; i++)
                    check(full[i].compareTo(low[i]) >= 0 && full[i].compareTo(high[i]) <= 0, "outside domain");
                for (var row : rows) {
                    var lhs = BigInteger.ZERO;
                    for (var term : row.terms().entrySet())
                        lhs = lhs.add(term.getValue().multiply(full[term.getKey()]));
                    check(lhs.compareTo(row.upper()) <= 0, "approximate point escaped");
                }
            }
            var stop = new AtomicBoolean();
            var limit = budget(stop);
            long held = limit.availableBytes();
            check(limit.tryReserve(held), "reserve guard");
            check(CountResidualFit.create(rows, low, high, limit) == null, "unreserved workspace");
            limit.release(held);
            try (var fit = CountResidualFit.create(rows, low, high, limit)) {
                check(fit != null && !fit.step(), "missing fit");
                stop.set(true);
                while (!fit.step()) {}
                throw new AssertionError("ignored cancellation");
            } catch (CancellationException expected) {
                check(limit.reservedBytes() == 0, "cancellation leak");
            }
            // The impossibility is invisible to the sparse fit. The exact
            // checker must still include the omitted singleton constraint.
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, BigInteger.ONE), BigInteger.ONE.negate()));
            check(solve(rows, low, high, 1024) == null, "infeasible point accepted");
        }
        System.out.println("Residual fit: signed boxes, singular columns, ordering, continuation, rejection and limits passed");
    }

    private static BigInteger[] solve(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, int work) {
        var budget = budget(new AtomicBoolean());
        try (var search = new CountStructureSearch(rows, low, high, budget, work).retained()) {
            while (true) {
                while (!search.step()) {}
                check(!search.infeasible(), "a fit cannot prove infeasibility");
                if (!search.paused()) return search.counts();
                check(search.counts() == null, "partial candidate");
                search.resume(97);
            }
        } finally {
            check(budget.reservedBytes() == 0, "workspace leak");
        }
    }

    private static PlanningBudget budget(AtomicBoolean stop) {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 8L << 20, stop::get, () -> 0L, true);
    }

    private static void check(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
