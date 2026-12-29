// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicInteger;
import static java.math.BigInteger.*;

/** The original CDCL and weighted probes share a stream. Enumerate it
 * once and check both the learned domains and all exported derivations. */
public final class HistoricalBooleanProofTest {
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] low, BigInteger[] high) {}
    private static long assignments, clauses, derivations, yields, checks, unresolved;

    private static boolean valid(List<ExactLinearProgram.Constraint> rows, BigInteger[] x) {
        for (var row : rows) {
            var sum = ZERO;
            for (var e : row.terms().entrySet()) sum = sum.add(e.getValue().multiply(x[e.getKey()]));
            if (sum.compareTo(row.upper()) > 0) return false;
        }
        return true;
    }

    private static List<BigInteger[]> enumerate(Model model) {
        var points = new ArrayList<BigInteger[]>();
        for (int mask = 0; mask < 1 << model.low.length; mask++) {
            var point = model.low.clone();
            for (int i = 0; i < point.length; i++) if ((mask & (1 << i)) != 0) point[i] = model.high[i];
            if (valid(model.rows, point)) points.add(point);
            assignments++;
        }
        return points;
    }

    private static void solve(Model model, List<BigInteger[]> solutions, PlanningBudget b,
                              int turn, boolean limited) {
        var journal = new CountProof.Journal((turn == 0 ? 32L : 128L) << 20);
        if (!limited) b.proofJournal(journal);
        try (var s = new CountCdcl(model.rows, model.low, model.high, b)) {
            if (turn == 0) {
                while (!s.step()) {}
            } else while (!CountFrontierChecks.visit(b, turn, s::step)) {
                if (s.counts() != null || s.infeasible()) throw new AssertionError("unfinished answer");
                yields++;
            }
            var counts = s.counts();
            if (counts != null) {
                if (s.infeasible() || solutions.stream().noneMatch(x -> Arrays.equals(x, counts)))
                    throw new AssertionError("invalid count word " + Arrays.toString(counts));
            } else if (s.infeasible()) {
                if (!solutions.isEmpty()) throw new AssertionError("false exclusion");
            } else if (!limited) throw new AssertionError("unresolved model " + checks);
            else unresolved++;
            for (var conflict : s.learnedConflicts()) {
                clauses++;
                for (var x : solutions) if (valid(conflict.assumptions(), x))
                    throw new AssertionError("learned conflict excludes " + Arrays.toString(x));
            }
        } catch (PlanningBudget.Exhausted | CancellationException stop) {
            if (!limited) throw stop;
            unresolved++;
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("unreleased workspace");
        }
        for (var entry : journal.entries()) {
            derivations += entry.derived().size();
            var verdict = CountProof.verify(entry, turn == 0 ? 2_000_000 : 8_000_000);
            if (verdict != CountProof.Verdict.VERIFIED)
                throw new AssertionError("learned clause " + verdict + " check=" + checks +
                        " size=" + entry.forbidden().size() + " work=" + b.searchWork());
        }
        for (var entry : journal.derivations()) {
            if (CountProof.verify(entry, turn == 0 ? 2_000_000 : 8_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("invalid weighted derivation");
            derivations += entry.steps().size();
        }
        checks++;
    }

    private static PlanningBudget budget(boolean retained) {
        return new PlanningBudget(0, retained ? 8_000_000 : 20_000_000, (retained ? 128L : 256L) << 20,
                () -> false, System::nanoTime);
    }

    private static void samples(boolean retained) {
        var rng = new Random(retained ? 9031003 : 98721645);
        for (int t = 0; t < (retained ? 2500 : 4000); t++) {
            int n = 2 + rng.nextInt(retained ? 8 : 7);
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            var plant = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = retained ? valueOf(rng.nextInt(7) - 3) : t % 7 == 0 ? ONE.shiftLeft(90).add(valueOf(i)) : ZERO;
                hi[i] = lo[i].add(rng.nextInt(retained ? 5 : 6) == 0 ? ZERO : ONE);
                if (!retained) plant[i] = rng.nextBoolean() ? lo[i] : hi[i];
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            int count = retained ? 2 + rng.nextInt(24) : 0;
            // The planted stream drew a fresh row bound on each iteration.
            for (int r = 0; r < (retained ? count : 4 + rng.nextInt(18)); r++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                var scale = t % 9 == 0 && !retained ? ONE.shiftLeft(150) : ONE;
                var rhs = retained ? ZERO : valueOf(rng.nextInt(7) - (t % 2 == 0 ? 0 : 3)).multiply(scale);
                for (int i = 0; i < n; i++) {
                    var a = valueOf(retained ? rng.nextInt(17) - 8 : rng.nextInt(11) - 5).multiply(scale);
                    if (a.signum() != 0) terms.put(i, a);
                    if (!retained) rhs = rhs.add(a.multiply(plant[i]));
                }
                rows.add(new ExactLinearProgram.Constraint(terms, retained ? valueOf(rng.nextInt(61) - 30) : rhs));
            }
            var model = new Model(rows, lo, hi);
            solve(model, enumerate(model), budget(retained), retained ? 17 + t % 127 : 0, false);
        }
    }

    private static Model pigeons(int holes, boolean pairs) {
        int n = holes * (holes + 1);
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int p = 0; p <= holes; p++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int h = 0; h < holes; h++) terms.put(p * holes + h, ONE.negate());
            rows.add(new ExactLinearProgram.Constraint(terms, ONE.negate()));
        }
        for (int h = 0; h < holes; h++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int p = 0; p <= holes; p++) {
                terms.put(p * holes + h, ONE);
                if (pairs) for (int q = p + 1; q <= holes; q++)
                    rows.add(new ExactLinearProgram.Constraint(Map.of(p * holes + h, ONE, q * holes + h, ONE), ONE));
            }
            if (!pairs) rows.add(new ExactLinearProgram.Constraint(terms, ONE));
        }
        return new Model(rows, lo, hi);
    }

    private static void contradiction(Model model) {
        var weights = new LinkedHashMap<Integer, BigInteger>();
        for (int r = 0; r < model.rows.size(); r++) weights.put(r, ONE);
        var sum = new CountProof.Combination(weights, ONE, new CountProof.Row(Map.of(), ONE.negate()));
        var proof = new CountProof.Derivation("capacity", model.low.length,
                model.rows.stream().map(CountProof::row).toList(), List.of(sum));
        if (CountProof.verify(proof, 2_000_000) != CountProof.Verdict.VERIFIED)
            throw new AssertionError("wrong pigeonhole rows");
    }

    public static void main(String[] args) {
        samples(false);
        samples(true);
        for (int h = 3; h <= 7; h++) {
            // With h+1 pigeons and h unit capacities, even the row sums
            // contradict each other. As in the original aggregate probe,
            // failure to settle is allowed and must not be counted as a proof.
            long open = unresolved;
            var aggregate = pigeons(h, false);
            contradiction(aggregate);
            solve(aggregate, List.of(), budget(false), 0, true);
            System.out.println("pigeons=" + (h + 1) + " " + (open == unresolved ? "proved" : "unresolved"));
            if (h <= 5) solve(pigeons(h, true), List.of(), budget(true), 17 + h, false);
        }
        var model = pigeons(4, true);
        for (int cap = 1; cap < 1800; cap += 7)
            solve(model, List.of(), new PlanningBudget(0, cap, 128L << 20, () -> false, System::nanoTime), 17, true);
        for (int stop = 1; stop < 600; stop += 3) {
            int at = stop;
            var calls = new AtomicInteger();
            solve(model, List.of(), new PlanningBudget(0, 1_000_000, 128L << 20,
                    () -> calls.incrementAndGet() > at, System::nanoTime), 17, true);
        }
        for (int mem = 1; mem < 50_000; mem += 499)
            solve(model, List.of(), new PlanningBudget(0, 1_000_000, mem, () -> false, System::nanoTime), 17, true);
        if (yields == 0) throw new AssertionError("no scheduler handoff");
        System.out.println("requests=" + checks + " assignments=" + assignments + " clauses=" + clauses +
                " weighted steps=" + derivations + " handoffs=" + yields);
    }
}
