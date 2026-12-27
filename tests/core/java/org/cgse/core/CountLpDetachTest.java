// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** An LP retains its own point coordinates, never another pool's cut cursor. */
public final class CountLpDetachTest {
    public static void main(String[] args) throws Exception {
        checkHandoff(false);
        checkHandoff(true);
    }

    private static void checkHandoff(boolean tighten) throws Exception {
        var budget = new PlanningBudget(0, 2_000_000, 64L << 20, () -> false, System::nanoTime);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var random = new Random(17);
        // Column zero is eliminated. The other columns have a planted Boolean
        // solution at indices 1, 4, 7, ... in the original coordinate order.
        int n = 17;
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        lo[0] = hi[0] = TWO;
        for (int r = 0; r < 2; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var rhs = ZERO;
            for (int i = 1; i < n; i++) {
                var coefficient = valueOf(1 + random.nextInt(1000));
                terms.put(i, coefficient);
                if (i % 3 == 1) rhs = rhs.add(coefficient);
            }
            rows.add(new ExactLinearProgram.Constraint(terms, rhs));
            terms.replaceAll((i, c) -> c.negate());
            rows.add(new ExactLinearProgram.Constraint(terms, rhs.negate()));
        }
        try (var original = new CountReduction(rows, lo, hi, budget)) {
            while (!original.step()) {}
            try (var lp = CountLpSearch.create(original, n, budget)) {
                if (lp == null) throw new AssertionError("Missing weighted LP");
                try (var first = CountModelViews.create(rows, lo, hi, budget)) {
                    blockWriter(lp, first, original, budget);
                    lp.detachView();
                }
                if (tighten) {
                    original.close();
                    lo = lo.clone();
                    lo[1] = ONE;
                }
                try (var next = CountModelViews.create(rows, lo, hi, budget);
                     var replacement = tighten ? new CountReduction(rows, lo, hi, budget) : null) {
                    if (replacement != null) while (!replacement.step()) {}
                    var scope = tighten ? replacement : original;
                    if (next == null || tighten && scope.variables() >= n - 1)
                        throw new AssertionError("Expected a new view pool and a smaller tightened domain");
                    lp.publishCuts(next, scope);
                    var writer = cursor(lp);
                    if (next.cutVersion() != 0 || writer != null && (writer.waiting() || writer.next != 0))
                        throw new AssertionError("Detached writer retained a transfer from the old pool");
                    lp.resume(1_000_000);
                    while (!lp.step()) {}
                    var x = lp.counts();
                    if (x == null || x.length != n || !x[0].equals(TWO))
                        throw new AssertionError("Lost the original LP coordinates");
                    for (int i = 1; i < n; i++)
                        if (!x[i].equals(ZERO) && !x[i].equals(ONE)) throw new AssertionError("Non-Boolean count");
                    for (var row : rows) {
                        var sum = ZERO;
                        for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(x[e.getKey()]));
                        if (sum.compareTo(row.upper()) > 0) throw new AssertionError("Invalid lifted point");
                    }
                    lp.publishCuts(next, scope);
                    if (next.cutVersion() != 0) throw new AssertionError("Published to a foreign pool");
                }
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked LP workspace");
    }

    private static void blockWriter(CountLpSearch lp, CountModelViews views, CountReduction reduction,
                                    PlanningBudget budget) throws ReflectiveOperationException {
        lp.shareRows();
        // Require a real certified publication before blocking the next transfer.
        while (lp.retained() && budget.remainingWork() > 0) {
            lp.resume(1024);
            while (!lp.step()) {}
            long held = views.cutVersion() == 0 ? 0 : budget.availableBytes();
            budget.reserve(held);
            try { lp.publishCuts(views, reduction); }
            finally { budget.release(held); }
            if (lp.retained() && held > 0 && cursor(lp).waiting()) return;
        }
        throw new AssertionError("No blocked transfer after a paid cut");
    }

    private static CountFactCursor cursor(CountLpSearch lp) throws ReflectiveOperationException {
        var field = CountLpSearch.class.getDeclaredField("publishedCuts");
        field.setAccessible(true);
        return (CountFactCursor) field.get(lp);
    }
}
