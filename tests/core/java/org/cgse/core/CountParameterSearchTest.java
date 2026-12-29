// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.ONE;
import static java.math.BigInteger.ZERO;
import static java.math.BigInteger.valueOf;

/** Cross-component choices must remain proposals, even on cancellation. */
public final class CountParameterSearchTest {
    private static int checks;

    public static void main(String[] args) {
        var random = new Random(4419582);
        var coupled = model(random, 4, 2, 39, false);
        var bands = model(random, 17, 0, 32, true);
        var quotas = model(random, 13, 0, 36, false);
        var balance = model(random, 12, 6, 37, false);
        coupled.solve();
        bands.solve();
        quotas.solve();
        balance.solve();
        interruptionBoundaries(coupled);
        interrupted(bands);
        interrupted(quotas);
        interrupted(coupled);
        failedFace();
        exhaustive(random);
        System.out.println("CountParameterSearchTest PASS checks=" + checks);
    }

    private record Model(int n, List<ExactLinearProgram.Constraint> rows, BigInteger[] witness) {
        void solve() {
            PlanningBudget b = budget(100000, 16L << 20);
            try (var bounds = new CountBounds(n, rows, b, rows.size())) {
                bounds.enableCandidates();
                while (!bounds.step()) {}
                var candidate = bounds.proposal();
                check(valid(rows, witness), "Broken independently planted witness");
                check(!bounds.blocked() && candidate != null && valid(rows, candidate.counts()),
                        "Invalid restored counts " + b.diagnostics());
            }
            check(b.reservedBytes() == 0, "Leaked solved model");
        }
    }

    private static Model model(Random random, int n, int rank, int bits, boolean bands) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var point = new BigInteger[n];
        long limit = 1L << bits;
        for (int i = 0; i < n; i++) {
            point[i] = valueOf(random.nextLong(limit / 8, limit * 7 / 8));
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), valueOf(limit)));
        }
        for (int i = 0; i < n; i++) {
            var axis = Map.of(i, valueOf(17), (i + 1) % n, valueOf(-3), (i + 2) % n, valueOf(5));
            var slack = i < rank ? ZERO : valueOf(bands ? random.nextInt(1, 6) : limit / 128);
            var center = dot(axis, point);
            rows.add(new ExactLinearProgram.Constraint(axis, center.add(slack)));
            if (bands || i < rank) {
                var reverse = new TreeMap<Integer, BigInteger>();
                axis.forEach((v, a) -> reverse.put(v, a.negate()));
                rows.add(new ExactLinearProgram.Constraint(reverse, slack.subtract(center)));
            } else {
                var other = Map.of(i, valueOf(-13), (i + n - 1) % n, valueOf(4));
                rows.add(new ExactLinearProgram.Constraint(other, dot(other, point).add(slack)));
            }
        }
        return new Model(n, List.copyOf(rows), point);
    }

    /** Every cut between paid elimination and publication visits, including
     * the checks of the candidate rows. No assumptions about phase ids. */
    private static void interruptionBoundaries(Model model) {
        int visits;
        var full = budget(100000, 4L << 20);
        try (var q = new CountBounds(model.n, model.rows, full, model.rows.size())) {
            q.enableCandidates();
            visits = CountFrontierChecks.finish(full, 1, q::step);
            check(visits > 0 && !q.blocked() && q.proposal() != null && valid(model.rows, q.proposal().counts()),
                    "Lost or misclassified a proposal across owner turns");
        }
        check(full.reservedBytes() == 0, "Leaked sliced candidate");
        int stopped = 0;
        for (int stop = 0; stop < visits; stop++) {
            var b = budget(100000, 4L << 20);
            try (var q = new CountBounds(model.n, model.rows, b, model.rows.size())) {
                q.enableCandidates();
                for (int i = 0; i < stop; i++)
                    check(!CountFrontierChecks.visit(b, 1, q::step), "Changed deterministic prefix");
                b.cancel();
                while (!q.step()) {}
                check(!q.blocked() && q.proposal() != null && valid(model.rows, q.proposal().counts()),
                        "Incomplete proposal escaped on interruption");
            } catch (CancellationException expected) {
                stopped++;
            }
            check(b.reservedBytes() == 0, "Leaked interrupted candidate");
        }
        check(stopped > 0, "Cancellation never reached the active search");
    }

    private static void interrupted(Model model) {
        // Exercise admission refusal, row-by-row suspension and cancellation
        // during elimination. None can publish a negative conclusion.
        for (long bytes : new long[]{512, 16 << 10, 64 << 10, 128 << 10, 4 << 20}) {
            for (int stop : new int[]{1, 45, 101, 180, 320, 512, 1024, Integer.MAX_VALUE}) {
                var b = budget(100000, bytes);
                try (var q = new CountBounds(model.n, model.rows, b, model.rows.size())) {
                    q.enableCandidates();
                    int iteration = 0;
                    while (true) {
                        if (++iteration == stop) b.cancel();
                        if (q.step()) break;
                    }
                    check(!q.blocked(), "Rejected known feasible model");
                    if (q.proposal() != null) check(valid(model.rows, q.proposal().counts()), "Partial counts");
                } catch (CancellationException allowed) {
                    check(stop != Integer.MAX_VALUE, "Unexpected cancellation");
                }
                check(b.reservedBytes() == 0 && b.peakBytes() <= bytes, "Leaked paused state " + bytes + " " + stop);
            }
        }
        for (int limit = 1; limit < 16384; limit *= 2) {
            var b = budget(limit, 4 << 20);
            try (var q = new CountBounds(model.n, model.rows, b, model.rows.size())) {
                q.enableCandidates();
                while (!q.step()) {}
                check(!q.blocked(), "False proof at work boundary");
            } catch (PlanningBudget.Exhausted expected) {
                check(b.remainingWork() == 0, "Unexpected exhaustion");
            }
            check(b.reservedBytes() == 0, "Leaked state at work boundary");
        }
    }

    private static void failedFace() {
        // z has no upper bound. Trying z=0 cannot start either x or y,
        // while z=10 and x=y=2 is feasible. Do not transfer that failure.
        var rows = List.of(
                new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(8000)),
                new ExactLinearProgram.Constraint(Map.of(1, ONE), valueOf(8000)),
                new ExactLinearProgram.Constraint(Map.of(0, valueOf(-2), 1, ONE), valueOf(-2)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, valueOf(-2)), valueOf(-2)),
                new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE, 2, ONE.negate()), valueOf(-6)));
        var b = budget(20000, 4 << 20);
        try (var q = new CountBounds(3, rows, b, rows.size())) {
            q.enableCandidates();
            while (!q.step()) {}
            check(!q.blocked() && valid(rows, new BigInteger[]{valueOf(2), valueOf(2), valueOf(10)}), "Lost unbounded producer");
            check(q.lowerBounds()[2].compareTo(valueOf(6)) >= 0, "Discarded propagation queue");
        }
        check(b.reservedBytes() == 0, "Leaked failed face");
    }

    private static void exhaustive(Random random) {
        int sat = 0, unsat = 0, proposals = 0;
        for (int i = 0; i < 220; i++) {
            var m = model(random, 3, i % 3, 3, true);
            var rows = new ArrayList<>(m.rows);
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, valueOf(3), 1, valueOf(-5), 2, valueOf(7)),
                    valueOf(random.nextInt(-35, 60))));
            Collections.shuffle(rows, random);
            var solutions = new ArrayList<BigInteger[]>();
            for (int x = 0; x <= 8; x++) for (int y = 0; y <= 8; y++) for (int z = 0; z <= 8; z++) {
                var point = new BigInteger[]{valueOf(x), valueOf(y), valueOf(z)};
                if (valid(rows, point)) solutions.add(point);
            }
            if (solutions.isEmpty()) unsat++;
            else sat++;
            var b = budget(32000, 4L << 20);
            try (var q = new CountBounds(3, rows, b, rows.size())) {
                q.enableCandidates();
                while (!q.step()) {}
                check(!q.blocked() || solutions.isEmpty(), "False integer proof");
                var lo = q.lowerBounds();
                var hi = q.upperBounds();
                for (var x : solutions) for (int v = 0; v < x.length; v++)
                    check(lo[v].compareTo(x[v]) <= 0 && hi[v].compareTo(x[v]) >= 0, "Pruned feasible point");
                // A ratio endpoint remains a hint. Accept a candidate only
                // after checking every original row and the enumerated set.
                if (q.proposal() != null && valid(rows, q.proposal().counts())) {
                    proposals++;
                    check(solutions.stream().anyMatch(p -> Arrays.equals(p, q.proposal().counts())),
                            "Valid candidate absent from exhaustive solutions");
                }
            }
            check(b.reservedBytes() == 0, "Unreleased exhaustive workspace");
        }
        check(sat > 40 && unsat > 40 && proposals > 30, "Insufficient enumeration coverage");
    }

    private static BigInteger dot(Map<Integer, BigInteger> row, BigInteger[] point) {
        var value = ZERO;
        for (var t : row.entrySet()) value = value.add(t.getValue().multiply(point[t.getKey()]));
        return value;
    }

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] point) {
        for (var v : point) if (v.signum() < 0) return false;
        for (var r : rows) if (dot(r.terms(), point).compareTo(r.upper()) > 0) return false;
        return true;
    }

    private static PlanningBudget budget(long work, long memory) {
        return new PlanningBudget(0, work, work, 0, memory, () -> false, System::nanoTime);
    }

    private static void check(boolean ok, String message) {
        checks++;
        if (!ok) throw new AssertionError(message);
    }
}
