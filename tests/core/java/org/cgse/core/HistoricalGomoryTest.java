// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;

/** Independent integer-point and certificate checks for dense and revised tableaux. */
public final class HistoricalGomoryTest {
    private static int cuts, proofs, paired;
    private static long feasible;

    public static void main(String[] args) {
        smallBoxes();
        int afterSmall = cuts;
        for (int seed = 0; seed < 1200; seed++) binary(64, seed, ONE, false);
        int afterBinary = cuts;
        for (int seed = 0; seed < 100; seed++)
            for (int exponent : new int[] {0, 35}) binary(8, seed, TEN.pow(exponent), true);
        if (afterSmall == 0 || afterBinary - afterSmall < 100 || cuts - afterBinary < 50 || cuts != proofs)
            throw new AssertionError("Missing independently replayed cuts " + cuts + "/" + proofs);
        wide();
        if (cuts != proofs || paired == 0) throw new AssertionError("Missing revised or wide proof");
        for (int stop = 0; stop < 6000; stop += 11) cancellation(stop);
        System.out.println("Gomory integer tableaux, revised and scaled controls, cuts=" + cuts +
                " proofs=" + proofs + " feasible integer points=" + feasible);
    }

    private static void smallBoxes() {
        var random = new Random(922318);
        for (int sample = 0; sample < 2000; sample++) {
            int n = 2 + random.nextInt(4);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            var objective = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), valueOf(4)));
                objective[i] = valueOf(random.nextInt(9) - 4);
            }
            for (int r = 0; r < 2 + random.nextInt(6); r++) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) {
                    var a = valueOf(random.nextInt(13) - 6);
                    if (sample % 19 == 0) a = a.shiftLeft(90);
                    if (a.signum() != 0) terms.put(i, a);
                }
                rows.add(new ExactLinearProgram.Constraint(terms, valueOf(random.nextInt(20) - 5)));
            }
            var budget = new PlanningBudget(0, 20_000_000, 256L << 20, () -> false, System::nanoTime);
            budget.proofJournal(new CountProof.Journal(16L << 20));
            try (var lp = new ExactLinearProgram(n, rows, objective, budget, null, true)) {
                while (!lp.step()) {}
                if (lp.result() == ExactLinearProgram.Result.OPTIMAL) {
                    try (var basis = lp.takeBasis()) { check(rows, lp.point(), basis, budget, 5, n); }
                }
            }
            replay(budget);
        }
    }

    private static List<ExactLinearProgram.Constraint> rows(int n, int seed, BigInteger scale) {
        var random = new Random(seed);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < n; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, scale), i < 6 ? scale : ZERO));
        for (int row = 0; row < 7; row++) {
            var terms = new TreeMap<Integer, BigInteger>();
            int limit = 0;
            for (int j = 0; j < 6; j++) {
                int v = random.nextInt(7) - 3;
                if (v != 0) terms.put(j, valueOf(v).multiply(scale));
                if (v > 0) limit += v;
            }
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf(limit / 2).multiply(scale)));
        }
        return rows;
    }

    private static BigInteger[] objective(int n, int seed) {
        var random = new Random(seed + 71);
        var result = new BigInteger[n];
        Arrays.fill(result, ZERO);
        for (int i = 0; i < 6; i++) result[i] = valueOf(random.nextInt(7) - 3);
        return result;
    }

    private static void binary(int n, int seed, BigInteger scale, boolean both) {
        var input = rows(n, seed, scale);
        var objective = objective(n, seed);
        var budget = new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime);
        budget.proofJournal(new CountProof.Journal(2L << 20));
        try (var lp = new ExactLinearProgram(n, input, objective, budget, null, true)) {
            while (!lp.step()) {}
            if (lp.result() != ExactLinearProgram.Result.OPTIMAL) throw new AssertionError("Missing LP optimum");
            try (var basis = lp.takeBasis()) {
                check(input, lp.point(), basis, budget, 2, 6);
                if (both && basis.basic != null) {
                    paired++;
                    try (var revised = new ExactLinearProgram.Basis(n, basis.constraints, objective, basis.basic, budget, 0)) {
                        check(input, lp.point(), revised, budget, 2, 6);
                    }
                }
            }
        }
        replay(budget);
    }

    private static void check(List<ExactLinearProgram.Constraint> rows, ExactRational[] optimum,
                              ExactLinearProgram.Basis basis, PlanningBudget budget, int radix, int free) {
        var cut = separate(basis, optimum, budget, false);
        if (cut != null) cuts++;
        int limit = (int) Math.pow(radix, free);
        var point = new BigInteger[optimum.length];
        Arrays.fill(point, ZERO);
        outer: for (int code = 0; code < limit; code++) {
            int x = code;
            for (int i = 0; i < free; i++) { point[i] = valueOf(x % radix); x /= radix; }
            for (var row : rows) if (!accepts(row, point)) continue outer;
            feasible++;
            if (cut != null && !accepts(cut, point)) throw new AssertionError("Excluded feasible integer point");
        }
    }

    private static boolean accepts(ExactLinearProgram.Constraint row, BigInteger[] point) {
        var sum = ZERO;
        for (var entry : row.terms().entrySet())
            sum = sum.add(entry.getValue().multiply(point[entry.getKey()]));
        return sum.compareTo(row.upper()) <= 0;
    }

    private static ExactLinearProgram.Constraint separate(ExactLinearProgram.Basis basis, ExactRational[] point,
                                                           PlanningBudget budget, boolean sliced) {
        if (basis == null) return null;
        try (var search = new CountGomory(basis, point, budget)) {
            if (sliced) CountFrontierChecks.finish(budget, 1, search::step);
            else while (!search.step()) {}
            return search.cut();
        }
    }

    private static void replay(PlanningBudget budget) {
        for (var proof : budget.proofJournal().rounding()) {
            if (CountProof.verify(proof, 4_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Invalid rounding proof");
            proofs++;
        }
        for (var proof : budget.proofJournal().derivations())
            if (CountProof.verify(proof, 4_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Invalid derivation");
        if (budget.reservedBytes() != 0) throw new AssertionError("Cut retained workspace");
    }

    private static void wide() {
        // 2 x <= 1 creates a fractional basic column. Remaining rows
        // have their own integral basic slacks and do not affect x.
        for (int width : new int[] {2, 129, 513}) {
            int n = width;
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, TWO), ONE));
            for (int i = 1; i < width; i++) rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ONE));
            var basic = new int[width];
            for (int i = 1; i < width; i++) basic[i] = n + i;
            var point = new ExactRational[n];
            Arrays.fill(point, ExactRational.ZERO);
            point[0] = new ExactRational(ONE, TWO);
            long work = -1;
            for (boolean sliced : List.of(false, true)) {
                var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
                budget.proofJournal(new CountProof.Journal(4L << 20));
                try (var basis = new ExactLinearProgram.Basis(n, rows, new BigInteger[n], basic, budget, 0)) {
                    var cut = separate(basis, point, budget, sliced);
                    if (cut == null || cut.upper().signum() != 0 || cut.terms().get(0).signum() <= 0)
                        throw new AssertionError("Lost exact cut after padding " + width);
                    cuts++;
                }
                replay(budget);
                if (work >= 0 && work != budget.searchWork()) throw new AssertionError("Duplicated factor work");
                work = budget.searchWork();
            }
            var tight = new PlanningBudget(0, 1_000_000, 256, () -> false, System::nanoTime);
            try (var basis = new ExactLinearProgram.Basis(n, rows, new BigInteger[n], basic, tight, 0)) {
                if (separate(basis, point, tight, true) != null || tight.reservedBytes() != 0)
                    throw new AssertionError("Memory refusal leaked a partial cut");
            }
        }
    }

    private static void cancellation(int stop) {
        boolean[] entered = {false};
        int[] polls = {0};
        var budget = new PlanningBudget(0, 4_000_000, 128L << 20,
                () -> entered[0] && polls[0]++ >= stop, System::nanoTime);
        try (var lp = new ExactLinearProgram(64, rows(64, 3, ONE), objective(64, 3), budget, null, true)) {
            while (!lp.step()) {}
            try (var basis = lp.takeBasis()) {
                entered[0] = true;
                separate(basis, lp.point(), budget, true);
            }
        } catch (CancellationException expected) {
            // A cancelled search does not establish a cut.
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Cancellation leak at " + stop);
    }
}
