// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** A miss at the last coefficient must leave the full cold solve affordable. */
public final class CountLpCacheBudgetTest {
    private static final int N = 8;
    private enum Kind { DENSE, SPARSE, BOOLEAN, INTEGER, EXACT }

    private static List<Constraint> matrix(boolean changed) {
        var rows = new ArrayList<Constraint>();
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < N; i++) {
            terms.put(i, changed && i == N - 1 ? valueOf(3) : TWO);
            rows.add(new Constraint(Map.of(i, ONE), ONE));
        }
        rows.add(new Constraint(terms, valueOf(7)));
        return List.copyOf(rows);
    }

    private static BigInteger[] vector(BigInteger value) {
        var x = new BigInteger[N];
        Arrays.fill(x, value);
        return x;
    }

    private static long run(Kind kind, boolean retained) {
        long writes = retained && kind == Kind.EXACT ? 4096 : 0;
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, writes, 16L << 20, () -> false, System::nanoTime);
        var prior = matrix(false);
        var changed = new ArrayList<>(prior);
        changed.set(N, matrix(true).get(N));
        var cost = vector(ONE);
        var lo = vector(ZERO);
        var hi = vector(ONE);
        var high = vector(valueOf(3));
        try (var dense = new CountNumericRelaxation.Session(); var sparse = new CountSparseRelaxation();
             var bool = new CountLpLearning.Session(false); var integer = new CountIntegerLpLearning()) {
            ExactLinearProgram.Basis basis = null;
            if (retained) switch (kind) {
                case DENSE -> require(dense.solve(N, prior, cost, b) != null, "No dense basis");
                case SPARSE -> require(sparse.solve(N, prior, cost, b) != null, "No sparse basis");
                case BOOLEAN -> { try (var x = bool.solve(prior, lo, hi, b)) { require(x != null, "No Boolean basis"); } }
                case INTEGER -> { try (var x = integer.solve(prior, lo, high, N, b)) { require(x != null, "No integer basis"); } }
                case EXACT -> {
                    try (var lp = new ExactRevisedProgram(N, prior, cost, b)) {
                        while (!lp.step()) {}
                        basis = lp.snapshot();
                        require(basis != null, "No exact basis");
                    }
                }
            }
            try (var ancestor = basis) {
                if (writes > 0) require(b.tryCacheCharge(b.remainingCachePreparationWork()), "Preparation setup");
                long prepared = b.cachePreparationWork();
                long before = b.threadTicks(), service = b.serviceTicks();
                switch (kind) {
                    case DENSE -> require(dense.solve(N, changed, cost, b) != null && dense.reused() == 0, "Stale dense basis");
                    case SPARSE -> require(sparse.solve(N, changed, cost, b) != null && !sparse.warm(), "Stale sparse basis");
                    case BOOLEAN -> { try (var x = bool.solve(changed, lo, hi, b)) { require(x != null, "Boolean cold solve lost"); } }
                    case INTEGER -> { try (var x = integer.solve(changed, lo, high, N, b)) { require(x != null, "Integer cold solve lost"); } }
                    case EXACT -> {
                        try (var lp = new ExactLinearProgram(N, changed, cost, b, ancestor, true)) {
                            while (!lp.step()) {}
                            require(!lp.hot() && lp.result() == ExactLinearProgram.Result.OPTIMAL, "Stale exact basis");
                        }
                    }
                }
                long paid = b.threadTicks() - before;
                long access = b.serviceTicks() - service - paid;
                System.out.println(kind + " retained=" + retained + " order_ticks=" + paid + " access_ticks=" + access);
                require(paid > 0 && b.cachePreparationWork() == prepared, "Lost real solve work");
                if (retained) require(access > 0 && b.cacheAccessWork() > 0, "Unmetered comparison " + kind);
                return paid;
            }
        } finally { require(b.reservedBytes() == 0, "Leaked " + kind); }
    }

    public static void main(String[] args) {
        for (var kind : Kind.values()) {
            if (args.length > 0 && !Arrays.asList(args).contains(kind.name())) continue;
            require(run(kind, false) == run(kind, true), "A failed comparison used order work " + kind);
        }
    }

    private static void require(boolean ok, String message) {
        if (!ok) throw new AssertionError(message);
    }
}
