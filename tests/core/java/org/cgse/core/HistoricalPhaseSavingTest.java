// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from PhaseSavingSafety-a42b4e8abc06; original source remains in tests/probes.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;

/** Replayed conclusions for the locking strategy across real yields and interruptions. */
public final class HistoricalPhaseSavingTest {
    private static int assignments, sat, unsat, resumes, cutoffs, cancelled, declined;

    private static boolean enumerate(int id, BigInteger[] low, int[] spans,
                                     BigInteger[] point, List<ExactLinearProgram.Constraint> rows) {
        if (id == point.length) {
            assignments++;
            for (var row : rows) {
                BigInteger total = BigInteger.ZERO;
                for (var term : row.terms().entrySet())
                    total = total.add(term.getValue().multiply(point[term.getKey()]));
                if (total.compareTo(row.upper()) > 0) return false;
            }
            return true;
        }
        boolean possible = false;
        for (int i = 0; i <= spans[id]; i++) {
            point[id] = low[id].add(BigInteger.valueOf(i));
            possible |= enumerate(id + 1, low, spans, point, rows);
        }
        return possible;
    }

    private static void model(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi,
                              boolean feasible, boolean required, long limit, long bytes, int cancelAt) {
        var checks = new AtomicInteger();
        var budget = new PlanningBudget(0, limit, bytes, () -> checks.incrementAndGet() >= cancelAt, System::nanoTime);
        try (var solver = new CountLcg(rows, lo, hi, budget, true).lockBranching()) {
            while (!CountFrontierChecks.visit(budget, 4096, solver::step)) {
                if (solver.infeasible() || solver.certificate() != null && solver.certificate().closed())
                    throw new AssertionError("Pause exported UNSAT");
                resumes++;
            }
            if (HistoricalCountAssertions.retained(rows, lo, hi, solver) != null) {
                if (!feasible) throw new AssertionError("False SAT");
                sat++;
            } else if (solver.infeasible()) {
                if (feasible) throw new AssertionError("False UNSAT");
                if (HistoricalCountAssertions.replay(rows, lo, hi, solver.certificate(), 20_000_000)
                        != CountProof.Verdict.VERIFIED) throw new AssertionError("Invalid certificate");
                unsat++;
            } else {
                if (required) throw new AssertionError("Undecided finite model");
                declined++;
            }
        } catch (PlanningBudget.Exhausted expected) {
            if (required) throw expected;
            cutoffs++;
        } catch (CancellationException expected) {
            if (checks.get() < cancelAt || required) throw expected;
            cancelled++;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Reservation leak");
        }
    }

    private static List<ExactLinearProgram.Constraint> pigeon(int pigeons, int holes) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < pigeons; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < holes; j++) terms.put(i * holes + j, BigInteger.ONE.negate());
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.ONE.negate()));
        }
        for (int j = 0; j < holes; j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < pigeons; i++) terms.put(i * holes + j, BigInteger.ONE);
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.ONE));
        }
        return rows;
    }

    public static void main(String[] args) {
        var rand = new Random(40961003);
        for (int test = 0; test < 1000; test++) {
            int n = 3 + rand.nextInt(4);
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            var planted = new BigInteger[n];
            int[] spans = new int[n];
            BigInteger offset = test % 13 == 0 ? BigInteger.TEN.pow(50) : BigInteger.valueOf(rand.nextInt(5) - 2);
            BigInteger scale = test % 17 == 0 ? BigInteger.TEN.pow(35) : BigInteger.ONE;
            for (int i = 0; i < n; i++) {
                lo[i] = offset.add(BigInteger.valueOf(rand.nextInt(3)));
                spans[i] = 1 + rand.nextInt(3);
                hi[i] = lo[i].add(BigInteger.valueOf(spans[i]));
                planted[i] = lo[i].add(BigInteger.valueOf(rand.nextInt(spans[i] + 1)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int r = 0; r < n + 2; r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                BigInteger b = BigInteger.ZERO;
                for (int i = 0; i < n; i++) {
                    int a = rand.nextInt(13) - 6;
                    if (a == 0) continue;
                    BigInteger c = BigInteger.valueOf(a).multiply(scale);
                    terms.put(i, c);
                    b = b.add(c.multiply(planted[i]));
                }
                b = b.add(BigInteger.valueOf(test % 3 == 0 ? rand.nextInt(5) : rand.nextInt(9) - 4).multiply(scale));
                rows.add(new ExactLinearProgram.Constraint(terms, b));
            }
            model(rows, lo, hi, enumerate(0, lo, spans, new BigInteger[n], rows),
                    true, 1_000_000, 64L << 20, Integer.MAX_VALUE);
        }
        if (sat + unsat != 1000 || sat == 0 || unsat == 0) throw new AssertionError("Incomplete truth tables");
        var rows = pigeon(6, 5);
        var lo = new BigInteger[30];
        var hi = new BigInteger[30];
        Arrays.fill(lo, BigInteger.ZERO);
        Arrays.fill(hi, BigInteger.ONE);
        model(rows, lo, hi, false, true, 4_000_000, 64L << 20, Integer.MAX_VALUE);
        for (int edge = 1; edge <= 4096; edge += 67) {
            model(rows, lo, hi, false, false, edge, 64L << 20, Integer.MAX_VALUE);
            model(rows, lo, hi, false, false, 1_000_000, 64L << 20, edge);
        }
        for (int edge = 8192; edge <= 65536; edge += 4093)
            model(rows, lo, hi, false, false, edge, 64L << 20, Integer.MAX_VALUE);
        for (long bytes = 1024; bytes <= 131072; bytes *= 2)
            model(rows, lo, hi, false, false, 100000, bytes, Integer.MAX_VALUE);
        if (cutoffs == 0 || resumes == 0 || cancelled == 0) throw new AssertionError("Missing interruptions");
        System.out.println("Finite assignments=" + assignments + ", witnesses=" + sat + ", proofs=" + unsat +
                ", yields=" + resumes + ", limits=" + cutoffs + ", cancellations=" + cancelled +
                ", optional declines=" + declined);
    }
}
