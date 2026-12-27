// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** Size ordered-literal links before building the PB representation. */
public final class CountDomainEncodingTest {
    private static void solve(boolean rowsTight, boolean impossible) {
        int n = rowsTight ? 128 : 64;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, rowsTight ? TWO : valueOf(8));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        if (rowsTight) {
            // 3969 input rows plus 128 monotonicity implications.
            pairs: for (int i = 0; i < n; i++) for (int j = i + 1; j < n; j++) {
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, j, ONE), TWO));
                if (rows.size() == 3969) break pairs;
            }
        } else {
            // 2021 * 4 * 8 + 64 * 7 * 2 entries, just above the PB term limit.
            sets: for (int i = 0; i < n; i++) for (int j = i + 1; j < n; j++)
                for (int k = j + 1; k < n; k++) for (int l = k + 1; l < n; l++) {
                    rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE, j, ONE, k, ONE, l, ONE), valueOf(4)));
                    if (rows.size() == 2021) break sets;
                }
        }
        // All ones satisfy every original row. Making one upper bound
        // negative is a contradiction since its coefficients are positive.
        if (impossible) rows.set(0, new ExactLinearProgram.Constraint(rows.get(0).terms(), ONE.negate()));
        var b = new PlanningBudget(0, 4_000_000, 128L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(24L << 20);
        b.proofJournal(journal);
        try (var search = new CountDomainSearch(rows, low, high, b, 1024).retained()) {
            for (;;) {
                while (!search.step()) {}
                if (!search.paused()) break;
                long before = b.searchWork();
                if (!search.step() || b.searchWork() != before) throw new AssertionError("Paused poll used work");
                search.resume(1024);
            }
            if (search.infeasible() != impossible || search.work() != b.searchWork())
                throw new AssertionError("Lost conclusion or billed initialization incorrectly");
            var x = search.counts();
            if ((x == null) != impossible) throw new AssertionError("Incorrect feasibility");
            if (x != null) {
                if (x.length != n) throw new AssertionError("Lost coordinates");
                for (int i = 0; i < n; i++) if (x[i].signum() < 0 || x[i].compareTo(high[i]) > 0)
                    throw new AssertionError("Domain violation");
                for (var row : rows) {
                    var sum = ZERO;
                    for (int i : row.terms().keySet()) sum = sum.add(x[i]);
                    if (sum.compareTo(row.upper()) > 0) throw new AssertionError("Row violation");
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Retained order workspace");
        if (impossible && journal.entries().stream().noneMatch(CountProof.Certificate::closed))
            throw new AssertionError("Missing local contradiction");
        for (var cert : journal.entries())
            if (CountProof.verify(cert, 10_000_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Invalid local proof");
    }

    public static void main(String[] args) {
        for (boolean rows : List.of(true, false)) for (boolean impossible : List.of(true, false)) solve(rows, impossible);
        System.out.println("Order encoding row and term boundaries preserved witnesses, proofs and charges");
    }
}
