// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.List;
import java.util.Map;

import static java.math.BigInteger.*;
import static org.cgse.core.CountProof.Verdict.*;

public final class CountSignedScopeTest {
    private static CountProof.Row row(int a, int b) {
        return new CountProof.Row(Map.of(0, valueOf(a)), valueOf(b));
    }

    private static void expect(CountProof.Verdict expected, CountProof.Verdict actual) {
        if (expected != actual) throw new AssertionError("Expected " + expected + ", got " + actual);
    }

    private static void signedReplay() {
        // Every point of [-2,-1] satisfies 2x <= -1. The intersection
        // with nonnegative counts is empty, so replay must translate it.
        var lo = new BigInteger[]{valueOf(-2)};
        var hi = new BigInteger[]{valueOf(-1)};
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, TWO), ONE.negate()));
        var premises = List.of(row(2,-1), row(-1,2), row(1,-1));
        var fake = new CountProof.Certificate("box", 1, premises, List.of(), List.of(), true);
        expect(INVALID, HistoricalCountAssertions.replay(rows, lo, hi, fake, 1024));
        var dual = new CountProof.Certificate("dual", 1, List.of(row(1,-1)), List.of(),
                List.of(new CountProof.Fraction(ONE,ONE)), true);
        expect(INVALID, HistoricalCountAssertions.replay(rows, lo, hi, dual, 1024));
        var alien = new CountProof.Certificate("alien bound", 1, List.of(row(1,-3)), List.of(), List.of(), true);
        expect(INVALID, HistoricalCountAssertions.replay(rows, lo, hi, alien, 1024));
        for (int cut : new int[]{-1,-2}) for (int limit : new int[]{-1,-3}) {
            var step = new CountProof.Combination(Map.of(0, ONE), TWO, row(1, cut));
            var exclusion = new CountProof.Certificate("exclusion", 1, premises,
                    List.of(List.of(row(1,limit))), List.of(), false, List.of(step));
            expect(cut == -1 && limit == -3 ? VERIFIED : INVALID,
                    HistoricalCountAssertions.replay(rows, lo, hi, exclusion, 1024));
            expect(INCOMPLETE, HistoricalCountAssertions.replay(rows, lo, hi, exclusion, 1));
        }
    }

    private static void binding(boolean signed) {
        // Both models are impossible. A signed search can keep its local
        // evidence, but only actual recipe counts can bind a CGR1 root.
        var b = new PlanningBudget(0, 1_000_000, 4L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(1L << 20);
        b.proofJournal(journal);
        var coords = new CountRootProof.Coordinates(GraphMode.FULL, List.of(31));
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(-2)));
        var lo = new BigInteger[]{signed ? ONE.negate() : ZERO};
        var hi = new BigInteger[]{signed ? ZERO : ONE};
        try (var views = CountModelViews.create(rows, lo, hi, b);
             var solver = new CountLcg(views.original(), views.domains(views.original()), b,
                     new CountProof.Source(journal, coords), true)) {
            while (!solver.step()) {}
            if (!solver.infeasible()) throw new AssertionError(b.diagnostics());
        }
        if (b.reservedBytes() != 0 || journal.entries().size() != 1) throw new AssertionError(b.diagnostics());
        var local = journal.entries().get(0);
        if (!local.closed()) throw new AssertionError("Missing closed local proof");
        expect(VERIFIED, HistoricalCountAssertions.replay(rows, lo, hi, local, 1024));
        var expected = new CountRootProof.Target(coords, List.of(row(1,-2), row(-1, signed ? 1 : 0), row(1, signed ? 0 : 1)));
        expect(signed ? INCOMPLETE : VERIFIED, CountProof.verify(expected, journal, 1024));
    }

    public static void main(String[] args) {
        signedReplay();
        binding(false);
        binding(true);
    }
}
