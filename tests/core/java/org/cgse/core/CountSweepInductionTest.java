// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;

/** Independent integer witnesses for apparent growth and actual forced divergence. */
public final class CountSweepInductionTest {
    private static final BigInteger N = ONE.negate();

    private static CountProof.Row row(BigInteger x, BigInteger y, BigInteger upper) {
        return new CountProof.Row(Map.of(0, x, 1, y), upper);
    }

    private static CountProof.Certificate closed(int variables, List<CountProof.Row> rows) {
        return new CountProof.Certificate("endpoint_replay", variables, rows, List.of(), List.of(), true);
    }

    private static void check(boolean ok, Object message) {
        if (!ok) throw new AssertionError(message);
    }

    private static void directions() {
        for (boolean reversed : List.of(false, true)) {
            for (var scale : List.of(ONE, TWO, valueOf(7), ONE.shiftLeft(128))) {
                // x >= s*y + 1 and s*y >= x. Consecutive passes need
                // different displacements for x and y if s > 1.
                var rows = new ArrayList<>(List.of(row(N, scale, N), row(ONE, scale.negate(), ZERO)));
                if (reversed) Collections.reverse(rows);
                var proof = closed(2, rows);
                long[] paid = {0};
                check(CountProof.verify(proof, 10_000, cost -> paid[0] += cost) == VERIFIED, rows);
                check(CountProof.verify(proof, paid[0]) == VERIFIED, "exact replay");
                check(CountProof.verify(proof, paid[0] - 1) == INCOMPLETE, "partial trajectory");
                for (var premise : rows)
                    check(CountProof.verify(closed(2, List.of(premise)), 10_000) == INVALID, premise);
                // y >= x/s - 1/s restores (1,0). An open side must keep it.
                check(CountProof.verify(closed(2, List.of(row(N, scale, N), row(ONE, scale.negate(), ONE))), 10_000) == INVALID, scale);
            }
            for (var scale : List.of(TWO, valueOf(7), valueOf(113))) {
                // Growth persists for many rounds but stops at (s,s-1).
                // Also mirror both endpoints around U, including a tight upper.
                var hi = scale.multiply(TWO);
                for (boolean mirror : List.of(false, true)) {
                    var rows = new ArrayList<>(List.of(
                            row(mirror ? ONE : N, mirror ? N : ONE, N),
                            row(mirror ? ONE.subtract(scale) : scale.subtract(ONE), mirror ? scale : scale.negate(), mirror ? hi : ZERO),
                            new CountProof.Row(Map.of(0, ONE), hi),
                            new CountProof.Row(Map.of(1, ONE), hi)));
                    if (reversed) Collections.reverse(rows);
                    witness(rows, new BigInteger[]{scale, mirror ? scale.add(ONE) : scale.subtract(ONE)});
                }
            }
        }
    }

    private static void witness(List<CountProof.Row> rows, BigInteger[] point) {
        for (var row : rows) {
            var sum = ZERO;
            for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(point[term.getKey()]));
            check(sum.compareTo(row.upper()) <= 0, "broken witness");
        }
        check(CountProof.verify(closed(point.length, rows), 200_000) == INVALID, rows);
    }

    private static void staggered() {
        for (int n = 3; n <= 11; n++) {
            var rows = new ArrayList<CountProof.Row>();
            for (int i = 0; i < n; i++) {
                rows.add(new CountProof.Row(Map.of(i, N, (i + 1) % n, ONE), i == 0 ? N : ZERO));
            }
            // A single scan need not move the entire chain. The unrelated
            // last endpoint tightens once, then stays fixed.
            rows.add(new CountProof.Row(Map.of(n, N), N));
            for (int i = 0; i < n; i++) {
                Collections.rotate(rows, 1);
                check(CountProof.verify(closed(n + 1, rows), 100_000) == VERIFIED, rows);
                var opened = new ArrayList<>(rows);
                opened.removeIf(row -> row.terms().containsKey(0) && N.equals(row.terms().get(0)));
                var point = new BigInteger[n + 1]; Arrays.fill(point, ONE);
                witness(opened, point);
            }
        }
    }

    private static void planted() {
        var random = new Random(834);
        for (int test = 0; test < 2000; test++) {
            int n = 2 + random.nextInt(4);
            var point = new BigInteger[n];
            var rows = new ArrayList<CountProof.Row>();
            for (int i = 0; i < n; i++) {
                point[i] = valueOf(random.nextInt(10));
                rows.add(new CountProof.Row(Map.of(i, ONE), valueOf(10)));
            }
            for (int r = 0; r < 3 * n; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                var limit = valueOf(random.nextInt(3));
                for (int i = 0; i < n; i++) if (random.nextBoolean()) {
                    var a = valueOf(random.nextInt(11) - 5);
                    terms.put(i, a); limit = limit.add(a.multiply(point[i]));
                }
                rows.add(new CountProof.Row(terms, limit));
            }
            Collections.shuffle(rows, random);
            witness(rows, point);
        }
    }

    private static List<ExactLinearProgram.Constraint> network(boolean feasible) {
        // Twice the first row plus the next two gives 2*c + e + 2*f <= -1.
        // Relaxing the second RHS by one restores (1,0,0,0,0,0).
        return List.of(
                new ExactLinearProgram.Constraint(Map.of(0, N, 2, ONE, 3, ONE, 4, ONE), N),
                new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, N, 3, N, 4, N), feasible ? TWO : ONE),
                new ExactLinearProgram.Constraint(Map.of(1, ONE, 3, N, 5, TWO), ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, N, 2, N, 3, ONE, 5, TWO.negate()), ZERO),
                new ExactLinearProgram.Constraint(Map.of(0, TWO.negate(), 1, N, 2, N), N));
    }

    private static long firstCut(long limit, boolean sliced, boolean stop, boolean feasible) {
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, limit, 4L << 20, cancelled::get, System::nanoTime);
        var journal = new CountProof.Journal(2L << 20);
        budget.proofJournal(journal);
        var low = new BigInteger[]{ONE, ZERO, ZERO, ZERO, ZERO, ZERO};
        try (var probe = new CountProbing(network(feasible), low, new BigInteger[6], budget)) {
            try {
                boolean done;
                do {
                    done = sliced ? CountFrontierChecks.visit(budget, 1, probe::step) : probe.step();
                    if (stop && budget.searchWork() > limit / 2) cancelled.set(true);
                } while (!done && (feasible || probe.cuts().isEmpty()));
                check(!stop, "ignored cancellation");
                if (feasible) {
                    check(!probe.infeasible(), "lost neighboring solution");
                    for (var cut : probe.cuts())
                        check(cut.terms().getOrDefault(0, ZERO).compareTo(cut.upper()) <= 0, cut);
                } else {
                    check(!probe.cuts().isEmpty(), "no verified failed bound");
                    check(!journal.entries().isEmpty(), "missing replay");
                }
                for (var receipt : journal.entries()) {
                    check(!receipt.closed(), "local exclusion promoted");
                    check(CountProof.verify(receipt, 100_000) == VERIFIED, receipt);
                }
                return budget.searchWork();
            } catch (PlanningBudget.Exhausted exhausted) {
                check(!stop && exhausted.limit() == PlanningBudget.Limit.SEARCH_LIMIT, "wrong external cutoff");
            } catch (CancellationException interrupted) {
                check(stop, "unexpected cancellation");
            }
            check(probe.cuts().isEmpty() && probe.learnedConflicts().isEmpty() && !probe.infeasible()
                    && journal.entries().isEmpty(), "interrupted witness licensed a cut");
            return 0;
        } finally {
            check(budget.reservedBytes() == 0, "retained replay workspace");
        }
    }

    private static void interruptedReplay() {
        // The feasible point is exponentially far away. The live account
        // must see the work while checking, even with no immediate bound.
        var m = ONE.shiftLeft(80);
        var proof = closed(2, List.of(row(N, ONE, N), row(m.subtract(ONE), m.negate(), ZERO)));
        var owner = new PlanningBudget[1];
        var b = owner[0] = new PlanningBudget(0, 100_000,
                () -> owner[0] != null && owner[0].searchWork() > 1024);
        try {
            CountProof.replay(proof, b, CountProof::verify);
            throw new AssertionError("invisible replay service");
        } catch (CancellationException cancelled) {
            check(b.searchWork() < 2048 && b.reservedBytes() == 0, "late cancellation");
        }
        check(CountProof.verify(proof, 4096) == INCOMPLETE, "unknown promoted to a contradiction");
    }

    public static void main(String[] args) {
        interruptedReplay();
        directions();
        staggered();
        planted();
        long paid = firstCut(100_000, false, false, false);
        check(paid > 0 && firstCut(paid, true, false, false) == paid, "restarted after handoff");
        check(firstCut(paid - 1, true, false, false) == 0, "cut without full payment");
        check(firstCut(paid, true, true, false) == 0, "partial cancellation");
        check(firstCut(100_000, true, false, true) > 0, "neighbor incomplete");
    }
}
