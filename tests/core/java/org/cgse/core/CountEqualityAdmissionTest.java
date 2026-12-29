// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Intersecting capacity rows give no reason to exclude sparse equations. */
public final class CountEqualityAdmissionTest {
    public static void main(String[] args) throws Exception {
        privateDomains();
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
                search.resume();
                check(CountAllocationLayout.offer(rows, lower, upper, budget).search() == null,
                        "Accepted intersecting groups");
                CountFrontierChecks.finish(search, budget, 4096);
                check(search.work() > 0 && !search.infeasible(), "Unfunded or invalid service");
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

    // Bound and message propagation both own their restrictions privately.
    private static void privateDomains() {
        var low = new BigInteger[130];
        var high = new BigInteger[130];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ZERO);
        high[0] = valueOf(3);
        high[1] = high[2] = ONE;
        var rows = CountEqualitySupportTest.pair(Map.of(0, ONE, 1, TWO, 2, valueOf(3)), valueOf(3));
        for (boolean messages : new boolean[]{true, false}) {
            var budget = new PlanningBudget(0, 40_000_000, 64L << 20, () -> false, System::nanoTime);
            try (var models = CountModelViews.create(rows, low, high, budget)) {
                models.compileLight();
                try (CountContinuation arm = messages ? CountMessageSearch.create(rows, low, high, budget, 37)
                        : CountSupportedSearch.create(rows, low, high, budget, true, null)) {
                    check(arm != null, "Lost candidate engine");
                    while (true) {
                        if (arm.paused()) arm.resume(37);
                        if (arm.step() && !arm.paused()) break;
                    }
                    check(arm.counts() != null, "Lost equality witness");
                    HistoricalCountAssertions.verify(rows, low, high, arm.counts());
                    var domains = models.domains(models.original());
                    check(Arrays.equals(domains.lower(), low) && Arrays.equals(domains.upper(), high) &&
                            domains.version() == 0 && models.conflictVersion() == 0, "Private domains escaped to facts");
                }
                budget.proofJournal(new CountProof.Journal(1L << 20));
                check(CountSupportedSearch.create(rows, low, high, budget, true, null) == null &&
                        CountMessageSearch.create(rows, low, high, budget, 37) == null, "Unexplained domains in proof");
            }
            check(budget.reservedBytes() == 0, "Portfolio ownership leaked");
        }
        var budget = new PlanningBudget(0, 500_000, 64L << 20, () -> false, System::nanoTime);
        try (var models = CountModelViews.create(rows, low, high, budget);
             var search = new CountViewSearch(models, budget)) {
            models.compileLight();
            search.resume();
            budget.charge(budget.remainingWork() - 4);
            long before = budget.threadTicks();
            check(search.retained() && budget.threadTicks() == before, "Last service hidden or poll charged work");
            try {
                CountFrontierChecks.finish(search, budget, 1);
                throw new AssertionError("Expected a hard search limit");
            } catch (PlanningBudget.Exhausted expected) {
                check(expected.limit() == PlanningBudget.Limit.SEARCH_LIMIT &&
                        search.counts() == null && !search.infeasible(), "Exhaustion changed proof scope");
            }
        }
        check(budget.reservedBytes() == 0, "Limit leaked search workspace");
    }
}
