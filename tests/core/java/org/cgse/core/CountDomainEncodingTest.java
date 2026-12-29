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
        try (var search = new CountDomainSearch(rows, low, high, b)) {
            var queue = new AnytimeQueue(b);
            queue.add(search);
            boolean done;
            do {
                try (var turn = queue.select().begin()) {
                    do { done = search.step(); } while (!done && !turn.yielded());
                    if (!done && (search.infeasible() || search.counts() != null))
                        throw new AssertionError("Unfinished domain exposed a conclusion");
                }
            } while (!done);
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

    private static void shifted(BigInteger width, boolean impossible, long bytes) {
        // The unique upper endpoint is well beyond long. A neighboring
        // fixed column changes the row bound without adding any literals.
        var floor = ONE.shiftLeft(90);
        var low = new BigInteger[]{floor, TWO};
        var high = new BigInteger[]{floor.add(width), TWO};
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, TWO),
                valueOf(impossible ? 3 : 4).subtract(high[0])));
        var b = new PlanningBudget(0, 1_000_000, bytes, () -> false, System::nanoTime);
        try (var search = new CountDomainSearch(rows, low, high, b)) {
            while (!search.step()) {}
            if (search.infeasible() != impossible || search.work() != b.searchWork())
                throw new AssertionError("Wrong shifted-domain status or charge");
            if (impossible ? search.counts() != null : !Arrays.equals(search.counts(), high))
                throw new AssertionError("Lost endpoint in shifted domain");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Retained shifted domain");
    }

    private static void symmetricBox(boolean impossible) {
        // A symmetric four-variable exact cardinality. The domain is still fully
        // bounded even when no integral point reaches half an odd requested sum.
        var low = new BigInteger[4];
        var high = new BigInteger[4];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        BigInteger demand = impossible ? valueOf(3) : TWO;
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, TWO, 1, TWO, 2, TWO, 3, TWO), demand),
                new ExactLinearProgram.Constraint(Map.of(0, TWO.negate(), 1, TWO.negate(),
                        2, TWO.negate(), 3, TWO.negate()), demand.negate()));
        var b = new PlanningBudget(0, 20_000, 1L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(1L << 20);
        b.proofJournal(journal);
        try (var search = new CountSymmetry(rows, low, high, b)) {
            while (!search.step()) {}
            if (search.infeasible() != impossible || (search.counts() == null) != impossible)
                throw new AssertionError("Lost symmetry conclusion");
            if (!impossible && !Arrays.stream(search.counts()).reduce(ZERO, BigInteger::add).equals(ONE))
                throw new AssertionError("Changed original cardinality");
        }
        if (b.reservedBytes() != 0 || journal.symmetries().isEmpty())
            throw new AssertionError("Unretained certificate or leaked symmetry workspace");
        for (var proof : journal.symmetries())
            if (CountProof.verify(proof, 20_000) != CountProof.Verdict.VERIFIED)
                throw new AssertionError("Invalid automorphism");
    }

    public static void main(String[] args) {
        symmetricBox(false);
        symmetricBox(true);
        for (boolean rows : List.of(true, false)) for (boolean impossible : List.of(true, false)) solve(rows, impossible);
        for (var width : List.of(valueOf(33), valueOf(129), ONE.shiftLeft(80)))
            for (boolean impossible : List.of(true, false)) shifted(width, impossible, 32L << 20);
        for (boolean impossible : List.of(true, false)) {
            // The order matrix alone fits, but adding CDCL does not.
            shifted(valueOf(700), impossible, 1L << 20);
            shifted(valueOf(Integer.MAX_VALUE), impossible, 1L << 20);
        }
        System.out.println("Order encoding row and term boundaries preserved witnesses, proofs and charges");
    }
}
