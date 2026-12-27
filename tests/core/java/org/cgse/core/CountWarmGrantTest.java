// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** An inherited matrix does not rebuild its columns before certifying a changed RHS. */
public final class CountWarmGrantTest {
    private static long solve(int n, int width, boolean append, long cap, int quantum) {
        var cost = new BigInteger[n];
        Arrays.fill(cost, ZERO);
        var rows = new ArrayList<Constraint>();
        for (int i = 0; i < n; i++) {
            var row = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < width; j++) row.put((i + j) % n, j == 0 ? TWO : ONE);
            rows.add(new Constraint(row, ONE));
        }
        var b = new PlanningBudget(0, cap, 64L << 20, () -> false, System::nanoTime);
        try (var source = new CountSparseRelaxation(true)) {
            var root = source.solve(n, List.copyOf(rows), cost, b, 100_000, 100_000);
            if (root == null || root.phaseOneInfeasible()) throw new AssertionError("parent missing");
            // All terms are nonnegative, so both child variants are impossible.
            if (append) rows.add(new Constraint(Map.of(0, ONE), ONE.negate()));
            else rows.set(0, new Constraint(rows.get(0).terms(), ONE.negate()));
            try (var saved = source.snapshot();
                 var child = ExactLinearProgram.probe(List.copyOf(rows), cost, b, saved)) {
                if (saved == null || child == null) throw new AssertionError("rejected a funded warm probe");
                long start = b.searchWork();
                while (!child.visit(quantum)) b.checkpoint();
                if (child.result() != ExactLinearProgram.Result.INFEASIBLE) throw new AssertionError("lost ray");
                var proof = CountProof.certificate("warm", n, rows, List.of(), child.certificate(), true);
                if (CountProof.verify(proof, 50_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("invalid ray");
                // The probe receives one quarter of the remaining request work.
                return start + 4 * (b.searchWork() - start);
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    public static void main(String[] args) {
        for (boolean append : new boolean[]{false, true}) {
            long tight = solve(256, 16, append, 2_000_000, 4096);
            for (int q : new int[]{1, 17, 4096})
                if (solve(256, 16, append, tight, q) != tight) throw new AssertionError("changed grant");
        }
        System.out.println("A warm grant covers its own replay without cold rebuild costs");
    }
}
