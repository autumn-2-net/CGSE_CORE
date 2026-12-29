// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

/** Independent checks for partially rejected prefixes and restored parent sums. */
public final class CountMatchingPrefixTest {
    public static void main(String[] args) {
        exhaustive();
        compositions();
        wideArithmetic();
        interrupted();
        System.out.println("Finite matching prefixes: 96 exhaustive models, 1100-bit rows, work/memory cutoffs and cancellation passed");
    }

    private static PlanningBudget budget(long memory) {
        return new PlanningBudget(0, 20_000_000, memory, () -> false, System::nanoTime);
    }

    private static void exhaustive() {
        var random = new Random(8102907);
        for (int trial = 0; trial < 96; trial++) {
            int n = 10, bits = new int[] { 0, 65, 257, 1100 }[trial % 4];
            BigInteger[] low = new BigInteger[n], high = new BigInteger[n], anchor = new BigInteger[n];
            Arrays.fill(low, BigInteger.ONE.shiftLeft(100).add(BigInteger.valueOf(trial)));
            for (int i = 0; i < n; i++) {
                high[i] = low[i].add(BigInteger.ONE);
                anchor[i] = low[i].add(BigInteger.valueOf(random.nextInt(2)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int d = 0; d < 4; d++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                BigInteger target = BigInteger.ZERO;
                for (int i = 0; i < n; i++) {
                    BigInteger a = BigInteger.valueOf(random.nextInt(15) - 7).shiftLeft(bits)
                            .add(BigInteger.valueOf(random.nextInt(5) - 2));
                    if (a.signum() != 0) terms.put(i, a);
                    target = target.add(a.multiply(anchor[i]));
                }
                if (trial % 3 == 0 && d == 0) target = target.add(BigInteger.ONE);
                BigInteger slack = BigInteger.valueOf(trial % 2);
                rows.add(new ExactLinearProgram.Constraint(terms, target.add(slack)));
                var opposite = new LinkedHashMap<Integer, BigInteger>();
                terms.forEach((id, value) -> opposite.put(id, value.negate()));
                rows.add(new ExactLinearProgram.Constraint(opposite, target.negate()));
            }
            Collections.shuffle(rows, random);
            boolean possible = false;
            for (int code = 0; code < 1 << n; code++) {
                BigInteger[] point = low.clone();
                for (int i = 0; i < n; i++) if ((code & 1 << i) != 0) point[i] = high[i];
                possible |= valid(rows, low, high, point);
            }
            var budget = budget(64L << 20);
            try (var match = new CountMeetInMiddle(rows, low, high, budget)) {
                while (!match.step()) {}
                check((match.counts() != null) == possible, "Lost prefix completion " + trial);
                check(match.infeasible() != possible, "Wrong finite-domain conclusion " + trial);
                if (possible) check(valid(rows, low, high, match.counts()), "Invalid restored prefix " + trial);
            }
            check(budget.reservedBytes() == 0, "Prefix workspace leaked");
        }
    }

    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}

    private static void compositions() {
        // A base-five equation uniquely determines each four-column vector.
        // Test the complete range of partial and full capacity groups, including
        // high shifted stock; encoding is independent of the composition cursor.
        int n = 4;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        var unit = new LinkedHashMap<Integer, BigInteger>();
        var weights = new LinkedHashMap<Integer, BigInteger>();
        BigInteger offset = BigInteger.ZERO, total = BigInteger.ZERO;
        for (int i = 0; i < n; i++) {
            low[i] = BigInteger.ONE.shiftLeft(90 + i).negate();
            high[i] = low[i].add(BigInteger.valueOf(4));
            unit.put(i, BigInteger.ONE);
            weights.put(i, BigInteger.valueOf(5).pow(i));
            offset = offset.add(low[i].multiply(weights.get(i)));
            total = total.add(low[i]);
        }
        for (int minimum : new int[]{0, 2, 4}) for (int code = 0; code < 625; code++) {
            int sum = 0;
            for (int digits = code; digits > 0; digits /= 5) sum += digits % 5;
            boolean possible = minimum <= sum && sum <= 4;
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            rows.add(new ExactLinearProgram.Constraint(unit, total.add(BigInteger.valueOf(4))));
            rows.add(new ExactLinearProgram.Constraint(negate(unit), total.add(BigInteger.valueOf(minimum)).negate()));
            var rhs = offset.add(BigInteger.valueOf(code));
            rows.add(new ExactLinearProgram.Constraint(weights, rhs));
            rows.add(new ExactLinearProgram.Constraint(negate(weights), rhs.negate()));
            Collections.shuffle(rows, new Random(195L * code + minimum));
            var b = budget(1L << 20);
            try (var search = new CountMeetInMiddle(rows, low, high, b)) {
                CountFrontierChecks.finish(search, b, 31);
                check(search.infeasible() == !possible && (search.counts() != null) == possible,
                        "Composition status " + code + "/" + minimum);
                if (possible) check(valid(rows, low, high, search.counts()), "Invalid composition rank");
            }
            check(b.reservedBytes() == 0, "Composition workspace retained");
        }
    }

    private static Map<Integer, BigInteger> negate(Map<Integer, BigInteger> row) {
        var result = new LinkedHashMap<Integer, BigInteger>();
        row.forEach((id, value) -> result.put(id, value.negate()));
        return result;
    }

    private static Model model(int variables, int bits) {
        var random = new Random(600133);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int d = 0; d < 8; d++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            var opposite = new LinkedHashMap<Integer, BigInteger>();
            BigInteger target = BigInteger.ZERO;
            for (int i = 0; i < variables; i++) {
                BigInteger a = BigInteger.valueOf(1 + random.nextInt(1000)).shiftLeft(bits)
                        .add(BigInteger.valueOf(random.nextInt(7)));
                terms.put(i, a);
                opposite.put(i, a.negate());
                if (i % 3 == 0) target = target.add(a);
            }
            rows.add(new ExactLinearProgram.Constraint(terms, target));
            rows.add(new ExactLinearProgram.Constraint(opposite, target.negate()));
        }
        BigInteger[] low = new BigInteger[variables], high = new BigInteger[variables];
        Arrays.fill(low, BigInteger.ZERO);
        Arrays.fill(high, BigInteger.ONE);
        return new Model(rows, low, high);
    }

    private static void wideArithmetic() {
        var model = model(24, 1100);
        var budget = budget(64L << 20);
        try (var match = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
            while (!match.step()) {}
            check(valid(model.rows, model.low, model.high, match.counts()), "Wide exact prefix arithmetic lost a planted witness");
        }
        check(budget.reservedBytes() == 0, "Wide prefix workspace leaked");
    }

    private static void interrupted() {
        var model = model(32, 0);
        for (int mode = 0; mode < 3; mode++) {
            var budget = mode == 0 ? new PlanningBudget(0, 2048, 64L << 20, () -> false, System::nanoTime)
                    : budget(mode == 1 ? 1L << 20 : 64L << 20);
            try (var match = new CountMeetInMiddle(model.rows, model.low, model.high, budget)) {
                if (mode == 2) {
                    while (budget.searchWork() < 20000) check(!match.step(), "Expected a live matching frontier");
                    budget.cancel();
                    boolean cancelled = false;
                    try { match.step(); } catch (CancellationException expected) { cancelled = true; }
                    check(cancelled, "Live prefix enumeration ignored cancellation");
                } else {
                    try {
                        while (!match.step()) {}
                        check(mode != 0, "Request budget was ignored");
                    } catch (PlanningBudget.Exhausted stop) {
                        if (mode != 0 || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw stop;
                    }
                    check(match.counts() == null && !match.infeasible(), "Cutoff became a negative proof");
                    if (mode == 0) check(budget.workRejected() && budget.searchWork() == 2049, "Matching exceeded the shared limit");
                    else check(budget.peakBytes() <= 1L << 20, "Prefix snapshots exceeded reservation cap");
                }
            }
            check(budget.reservedBytes() == 0, "Interrupted prefix workspace leaked");
        }
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high, BigInteger[] values) {
        if (values == null || values.length != low.length) return false;
        for (int i = 0; i < values.length; i++)
            if (values[i].compareTo(low[i]) < 0 || values[i].compareTo(high[i]) > 0) return false;
        for (var row : rows) {
            BigInteger total = BigInteger.ZERO;
            for (var term : row.terms().entrySet()) total = total.add(term.getValue().multiply(values[term.getKey()]));
            if (total.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
