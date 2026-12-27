// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Intersecting capacity rows give no reason to exclude sparse equations. */
public final class CountEqualityAdmissionTest {
    public static void main(String[] args) throws Exception {
        for (boolean reverse : new boolean[]{false, true}) {
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            int n = 160;
            for (int i = 1; i <= 4; i++)
                rows.addAll(CountEqualitySupportTest.pair(Map.of(0, ONE, i, ONE), TWO));
            for (int i = 0; i < n; i++)
                rows.addAll(CountEqualitySupportTest.pair(Map.of(i, ONE, (i + 1) % n, TWO,
                        (i + 7) % n, valueOf(3), (i + 19) % n, valueOf(5)), valueOf(11)));
            // The all-ones assignment is a witness in both row orders.
            if (reverse) Collections.reverse(rows);
            var lower = new BigInteger[n];
            var upper = new BigInteger[n];
            Arrays.fill(lower, ZERO);
            Arrays.fill(upper, valueOf(3));
            var budget = new PlanningBudget(0, 262144, 16L << 20, () -> false, System::nanoTime);
            try (var models = CountModelViews.create(rows, lower, upper, budget);
                 var search = new CountViewSearch(models, budget)) {
                models.compileLight();
                search.resume(4096);
                check(!search.hasGroupedPartition(), "Accepted intersecting groups");
                while (!search.step()) {}
                check(search.work() > 0 && !search.infeasible(), "Unfunded or invalid initial service");

                // Isolate the post-sample opportunity without injecting work,
                // a count assignment or a bound into either solver.
                var scout = CountViewSearch.class.getDeclaredMethod("addEqualityScout", boolean.class);
                scout.setAccessible(true);
                search.mode(CountPortfolioPolicy.Mode.PROOF);
                check(!(boolean) scout.invoke(search, true), "Private support entered proof-only service");
                search.mode(CountPortfolioPolicy.Mode.FIRST_WITNESS);
                budget.proofJournal(new CountProof.Journal(1L << 20));
                check(!(boolean) scout.invoke(search, true), "Private support entered proof journal");
                budget.proofJournal(null);
                check((boolean) scout.invoke(search, true), "Structural hint blocked all equality searches");
                long work = budget.nodes();
                check(search.messageCompletionQuantum() > 0, "Missing service window");
                check(!(boolean) scout.invoke(search, true), "Duplicate service");
                check(budget.nodes() == work, "Observing an owned window spent work");

                while (search.counts() == null && search.resumable(4096)) {
                    search.resume(4096);
                    while (!search.step()) {}
                    check(!search.infeasible(), "False proof on a planted assignment");
                }
                var answer = search.counts();
                check(answer != null && answer.length == n, "No restored witness");
                for (var v : answer) check(v.signum() >= 0 && v.compareTo(valueOf(3)) <= 0, "Outside box");
                for (var row : rows) {
                    BigInteger total = ZERO;
                    for (var t : row.terms().entrySet())
                        total = total.add(t.getValue().multiply(answer[t.getKey()]));
                    check(total.compareTo(row.upper()) <= 0, "Original row violated");
                }
            }
            check(budget.reservedBytes() == 0, "Leaked a portfolio arm");
        }
        System.out.println("Sparse equations retained after overlapping group rejection");
    }

    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}
