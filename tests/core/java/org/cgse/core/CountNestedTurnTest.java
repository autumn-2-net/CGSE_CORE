// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.*;

/** A parent grants a single slice even if its retained child reaches an old deadline. */
public final class CountNestedTurnTest {
    public static void main(String[] args) throws Exception {
        var random = new Random(117);
        var low = new BigInteger[144];
        var high = low.clone();
        var point = low.clone();
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.valueOf(7));
        for (int i = 0; i < point.length; i++) point[i] = BigInteger.valueOf(random.nextInt(8));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int[] weights = {-13, -7, -3, 2, 5, 11};
        for (int r = 0; r < low.length / 2; r++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            // Two separate blocks give the separator a real retained child.
            while (terms.size() < 7)
                terms.put(2 * random.nextInt(low.length / 2) + r % 2, BigInteger.valueOf(weights[random.nextInt(weights.length)]));
            var rhs = BigInteger.ZERO;
            for (var t : terms.entrySet()) rhs = rhs.add(t.getValue().multiply(point[t.getKey()]));
            rows.addAll(CountEqualitySupportTest.pair(terms, rhs));
        }
        if (args.length == 0 || args[0].equals("support")) {
            var worker = Executors.newSingleThreadExecutor();
            try {
                for (boolean domains : new boolean[]{false, true}) {
                    var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
                    try (var s = CountSupportedSearch.create(rows, low, high, budget, 4096, domains)) {
                        check(s != null, "Support not admitted");
                        long deadline = s.work(); // construction precedes the first scheduled visit
                        for (int visit = 0; visit < 32; visit++) {
                            long q = visit % 3 == 0 ? 4096 : visit % 3 == 1 ? 1 : 137;
                            deadline += q;
                            long limit = deadline;
                            budget.charge(173); // a different arm
                            if ((visit & 1) == 0) serve(s, budget, q, limit);
                            else worker.submit(() -> serve(s, budget, q, limit)).get(10, TimeUnit.SECONDS);
                            check(s.work() == budget.searchWork() - 173L * (visit + 1), "Foreign work entered a slice");
                            if (!s.paused()) {
                                valid(rows, high, s.counts());
                                break;
                            }
                        }
                    }
                    check(budget.reservedBytes() == 0, "Support retained memory");
                }
            } finally { worker.shutdownNow(); }
        }
        high[0] = null; // Force the wide path and avoid the finite repair lattice.
        if (args.length == 0 || args[0].equals("interface")) {
            var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
            try (var c = new CountConditionalSearch(rows, low, high, budget, 4096)) {
                long deadline = 4096;
                for (int visit = 0; visit < 24; visit++) {
                    if (visit > 0) {
                        long q = (visit & 1) == 0 ? 1024 : 4096;
                        deadline += q;
                        c.resume(q);
                    }
                    while (!c.step()) {}
                    check(!c.infeasible(), "False contradiction");
                    if (!c.paused()) {
                        valid(rows, high, c.counts());
                        break;
                    }
                    check(budget.searchWork() >= deadline, "Returned an unused visit for an expired child");
                }
            }
            check(budget.reservedBytes() == 0, "Conditional search retained memory");
        }
        if (args.length == 0 || args[0].equals("separator")) {
            var budget = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
            try (var s = new CountSeparator(rows, low, high, budget, 4096).retained()) {
                long deadline = 4096;
                for (int visit = 0; visit < 24; visit++) {
                    if (visit > 0) {
                        long q = (visit & 1) == 0 ? 4096 : 1024;
                        deadline = s.work() + q;
                        s.resume(q);
                    }
                    while (!s.step()) {}
                    check(!s.infeasible(), "Separator rejected a planted solution");
                    if (!s.paused()) {
                        valid(rows, high, s.counts());
                        break;
                    }
                    check(s.work() >= deadline, "Replayed a stale interface pause");
                }
            }
            check(budget.reservedBytes() == 0, "Separator retained memory");
        }
        System.out.println("Nested search turns passed");
    }

    private static void serve(CountSupportedSearch s, PlanningBudget budget, long q, long deadline) {
        s.resume(q);
        while (true) {
            long previous = s.work(), started = budget.threadSearchTicks();
            if (s.step()) break;
            check(previous < deadline, "Started work before repaying the previous atomic step");
            check(budget.threadSearchTicks() > started, "Reissued the remainder to a paused child");
        }
        if (s.paused()) check(s.work() >= deadline, "Unused support visit");
    }

    private static void valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] high, BigInteger[] x) {
        check(x != null && x.length == high.length, "Missing witness");
        for (int i = 0; i < x.length; i++)
            check(x[i].signum() >= 0 && (high[i] == null || x[i].compareTo(high[i]) <= 0), "Outside domain");
        for (var row : rows) {
            var sum = BigInteger.ZERO;
            for (var t : row.terms().entrySet()) sum = sum.add(t.getValue().multiply(x[t.getKey()]));
            check(sum.compareTo(row.upper()) <= 0, "Invalid witness");
        }
    }

    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}