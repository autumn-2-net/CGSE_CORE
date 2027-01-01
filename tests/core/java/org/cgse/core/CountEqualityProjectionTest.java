// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.ExactLinearProgram.Constraint;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicBoolean;

import static java.math.BigInteger.*;

/** Exact projected equalities must be sufficient in the original coordinates. */
public final class CountEqualityProjectionTest {
    static final long GRANT = 60_000_000L, BYTES = 16L << 20;
    static final int N = 97;

    // x+y=5, x-y=1 fixes each pair to (3,2). Replacing the last
    // difference with zero forces 2*x=5. All coordinates are active.
    private static void sparseBlocks() {
        int n = 1024;
        for (boolean odd : new boolean[]{true, false}) {
            var rows = new ArrayList<Constraint>();
            for (int i = 0; i < n; i += 2) {
                for (var sign : List.of(ONE, ONE.negate())) {
                    rows.add(new Constraint(Map.of(i, sign, i + 1, sign), sign.multiply(valueOf(5))));
                    rows.add(new Constraint(Map.of(i, sign, i + 1, sign.negate()), odd && i + 2 == n ? ZERO : sign));
                }
            }
            var c = run(rows, n, true, budget(GRANT, BYTES), null);
            check(c.negative == odd, "Large sparse parity disagreement");
            var h = run(rows, n, false, budget(GRANT, BYTES), new CountProof.Journal(8L << 20));
            check(!h.cuts.isEmpty(), "Large sparse cut system not reached");
            if (!odd) for (var cut : h.cuts) {
                var lhs = ZERO;
                for (var term : cut.terms().entrySet())
                    lhs = lhs.add(term.getValue().multiply(valueOf(3 - (term.getKey() & 1))));
                check(lhs.compareTo(cut.upper()) <= 0, "Excluded a planted sparse pair");
            }
        }
    }

    public static void main(String[] args) {
        sparseBlocks();
        for (int rhs : new int[]{1, 2}) {
            var rows = input(N, 4, rhs, true);
            for (boolean c : new boolean[]{false, true}) {
                var expected = run(rows, N, c, budget(GRANT, BYTES), null);
                var sliced = run(rows, N, c, budget(GRANT, BYTES), null, true);
                check(sliced.cuts.equals(expected.cuts) && sliced.negative == expected.negative &&
                        sliced.ticks == expected.ticks, "Slice changed elimination, replay or cost");
            }
        }
        for (int n : new int[]{96, 97, 16384}) for (int size : new int[]{4, 1024, 1025}) {
            for (int rhs : new int[]{1, 2}) {
                var rows = input(n, size, rhs, true);
                Collections.shuffle(rows, new Random(1630L + size + rhs));
                var c = run(rows, n, true, budget(GRANT, BYTES), null);
                var h = run(rows, n, false, budget(GRANT, BYTES), null);
                check(c.negative == (rhs == 1), "wrong divisibility verdict");
                int y = n - 5;
                check(h.cuts.contains(new Constraint(Map.of(y, ONE), TWO)), "wrong upper coordinate");
                check(h.cuts.contains(new Constraint(Map.of(y, ONE.negate()), valueOf(rhs == 1 ? -3 : -2))),
                        "wrong lower coordinate");
                if (rhs == 2) checkWitness(rows, h.cuts, n, 4, 2);
            }
        }
        var weakened = input(N, 1025, 1, false);
        checkWitness(weakened, List.of(), N, 3, 3);
        for (boolean c : new boolean[]{true, false}) {
            var weak = run(weakened, N, c, budget(GRANT, BYTES), null);
            check(!weak.negative && weak.cuts.isEmpty(), "invented a missing opposite");
            var rows = input(N, 1025, 1, true);
            var shortRun = run(rows, N, c, budget(c ? 32767 : 262143, BYTES), null);
            var reference = run(rows, N, c, budget(GRANT, BYTES), null);
            check(shortRun.negative == reference.negative && shortRun.cuts.equals(reference.cuts),
                    "paid projection differs from the verified reference");
            var refused = budget(1, BYTES);
            var journal = new CountProof.Journal(1L << 20);
            try {
                var stopped = run(rows, N, c, refused, journal);
                check(!stopped.negative && stopped.cuts.isEmpty(), "unpaid projection");
            } catch (PlanningBudget.Exhausted exhausted) {
                check(exhausted.limit() == PlanningStatus.Stop.SEARCH_LIMIT, "unexpected refusal");
            }
            check(journal.divisibility().isEmpty() && journal.derivations().isEmpty() &&
                    refused.reservedBytes() == 0, "interrupted projection retained evidence or memory");
            var tight = run(rows, N, c, budget(GRANT, 1024), null);
            check(!tight.negative && tight.cuts.isEmpty(), "memory refusal created evidence");
            cancellation(rows, c);
        }
        determinants();
        System.out.println("Original-coordinate equality proofs, counterexamples and resource guards passed");
    }

    private static void determinants() {
        var random = new Random(1630);
        for (int k = 0; k < 24; k++) {
            int a = random.nextInt(5) + 1, b = random.nextInt(6) + 1;
            int c = random.nextInt(6) + 1, d = -random.nextInt(5) - 1;
            int p = a * 5 + b * 6, q = c * 5 + d * 6 + k % 2;
            int det = a * d - b * c, x = p * d - b * q, y = a * q - p * c;
            boolean integer = x % det == 0 && y % det == 0;
            var rows = new ArrayList<Constraint>();
            for (int s : new int[]{1, -1}) {
                rows.add(new Constraint(Map.of(5, valueOf(a * s), 140, valueOf(b * s)), valueOf(p * s)));
                rows.add(new Constraint(Map.of(5, valueOf(c * s), 140, valueOf(d * s)), valueOf(q * s)));
            }
            rows.addAll(Collections.nCopies(1021, new Constraint(Map.of(0, ONE.negate()), ZERO)));
            Collections.shuffle(rows, random);
            var cc = run(rows, 141, true, budget(GRANT, BYTES), null);
            var hh = run(rows, 141, false, budget(GRANT, BYTES), null);
            check(cc.negative != integer, "determinant oracle " + k);
            if (integer) for (var cut : hh.cuts) {
                BigInteger lhs = ZERO;
                for (var e : cut.terms().entrySet()) {
                    check(e.getKey() == 5 || e.getKey() == 140, "unexpected projected column");
                    lhs = lhs.add(e.getValue().multiply(valueOf((e.getKey() == 5 ? x : y) / det)));
                }
                check(lhs.compareTo(cut.upper()) <= 0, "cut excludes exact solution " + k);
            }
        }
    }

    // Core: x+y+z=6 and x-y+z=rhs, or just the <= side of the latter.
    // Pair rows, then explicit domain rows, then distinct two-term capacities.
    static List<Constraint> input(int n, int count, int rhs, boolean both) {
        int x = 3, y = n - 5, z = n - 1;
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(Map.of(x, ONE, y, ONE, z, ONE), valueOf(6)));
        rows.add(new Constraint(Map.of(x, ONE.negate(), y, ONE.negate(), z, ONE.negate()), valueOf(-6)));
        rows.add(new Constraint(Map.of(x, ONE, y, ONE.negate(), z, ONE), valueOf(rhs)));
        if (both) rows.add(new Constraint(Map.of(x, ONE.negate(), y, ONE, z, ONE.negate()), valueOf(-rhs)));
        for (int i = 0; i < n && rows.size() < count; i++) {
            rows.add(new Constraint(Map.of(i, ONE.negate()), ZERO));
            if (rows.size() < count)
                rows.add(new Constraint(Map.of(i, ONE), i == x || i == y || i == z ? valueOf(9) : TWO));
        }
        for (int i = 0; i < n && rows.size() < count; i++)
            for (int j = i + 1; j < n && rows.size() < count; j++)
                if (i != x && i != y && i != z && j != x && j != y && j != z)
                    rows.add(new Constraint(Map.of(i, ONE, j, ONE), valueOf(3)));
        check(rows.size() == count, "incomplete fixture");
        return rows;
    }

    static void checkWitness(List<Constraint> rows, List<Constraint> cuts, int n, long x, long y) {
        BigInteger[] point = new BigInteger[n];
        Arrays.fill(point, ZERO);
        point[3] = valueOf(x);
        point[n - 5] = valueOf(y);
        for (var set : List.of(rows, cuts)) for (var row : set) {
            BigInteger value = ZERO;
            for (var e : row.terms().entrySet()) value = value.add(e.getValue().multiply(point[e.getKey()]));
            check(value.compareTo(row.upper()) <= 0, "violated original witness");
        }
    }

    static PlanningBudget budget(long work, long bytes) {
        return new PlanningBudget(0, work, bytes, () -> false, System::nanoTime);
    }

    record Outcome(boolean negative, List<Constraint> cuts, int steps, long ticks, long peak) {}

    static Outcome run(List<Constraint> rows, int variables, boolean congruence, PlanningBudget budget,
                       CountProof.Journal archive) {
        return run(rows, variables, congruence, budget, archive, false);
    }

    static Outcome run(List<Constraint> rows, int variables, boolean congruence, PlanningBudget budget,
                       CountProof.Journal archive, boolean sliced) {
        var journal = archive != null ? archive : new CountProof.Journal(1L << 20);
        budget.proofJournal(journal);
        boolean negative = false;
        List<Constraint> cuts = List.of();
        int steps = 0;
        if (congruence) {
            try (var search = new CountCongruence(rows, variables, budget)) {
                while (!(sliced ? CountFrontierChecks.visit(budget, 1, search::step) : search.step()))
                    check(++steps < 100000, "stalled congruence");
                negative = search.infeasible();
            }
        } else {
            try (var search = new CountHermite(rows, variables, budget)) {
                while (!(sliced ? CountFrontierChecks.visit(budget, 1, search::step) : search.step()))
                    check(++steps < 100000, "stalled Hermite");
                cuts = search.cuts();
            }
        }
        check(budget.reservedBytes() == 0, "leaked reservation");
        check(journal.divisibility().size() == (negative ? 1 : 0), "missing divisibility proof");
        check(journal.derivations().size() == (cuts.isEmpty() ? 0 : 1), "missing cut derivation");
        for (var proof : journal.divisibility()) {
            check(proof.variables() == variables, "compressed proof width");
            original(rows, proof.axioms());
            check(CountProof.verify(proof, 1000000) == CountProof.Verdict.VERIFIED, "bad proof");
            var tampered = new CountProof.Divisibility(proof.scope(), variables, proof.axioms(),
                    Collections.nCopies(proof.multipliers().size(), ZERO));
            check(CountProof.verify(tampered, 1000000) == CountProof.Verdict.INVALID, "accepted zero weights");
        }
        for (var proof : journal.derivations()) {
            check(proof.variables() == variables, "compressed derivation width");
            original(rows, proof.axioms());
            check(CountProof.verify(proof, 1000000) == CountProof.Verdict.VERIFIED, "bad cuts");
            check(proof.steps().stream().map(CountProof.Combination::consequence).toList()
                    .equals(cuts.stream().map(CountProof::row).toList()), "derived rows differ");
            var step = proof.steps().get(0);
            var wrong = new CountProof.Row(step.consequence().terms(), step.consequence().upper().subtract(ONE));
            var forged = new CountProof.Combination(step.parents(), step.divisor(), wrong);
            var tampered = new CountProof.Derivation(proof.scope(), variables, proof.axioms(), List.of(forged));
            check(CountProof.verify(tampered, 1000000) == CountProof.Verdict.INVALID, "accepted altered cut");
        }
        return new Outcome(negative, cuts, steps, budget.searchTicks(), budget.peakBytes());
    }

    private static void original(List<Constraint> rows, List<CountProof.Row> axioms) {
        for (var premise : axioms)
            check(rows.contains(new Constraint(premise.terms(), premise.upper())), "premise not in original");
    }

    private static void cancellation(List<Constraint> rows, boolean congruence) {
        var cancelled = new AtomicBoolean();
        var budget = new PlanningBudget(0, GRANT, BYTES, cancelled::get, System::nanoTime);
        try {
            if (congruence) try (var c = new CountCongruence(rows, N, budget)) {
                check(!c.step(), "expected a live projected congruence");
                cancelled.set(true);
                c.step();
            } else try (var h = new CountHermite(rows, N, budget)) {
                check(!h.step(), "expected a live projected Hermite");
                cancelled.set(true);
                h.step();
            }
            throw new AssertionError("ignored cancellation");
        } catch (CancellationException expected) {
            check(budget.reservedBytes() == 0, "leak after cancellation");
        }
    }

    static void check(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
