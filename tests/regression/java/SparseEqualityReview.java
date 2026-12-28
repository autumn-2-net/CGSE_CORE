// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Production count-stage admission and execution, using the portable corpus embedding. */
public final class SparseEqualityReview {
    public static void main(String[] args) {
        for (int order = 0; order < 3; order++) {
            int n = 32;
            var random = new Random(731103 + order);
            var ids = new ArrayList<Integer>();
            for (int i = 0; i < n; i++) ids.add(i);
            Collections.shuffle(ids, random);
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int sign : new int[] {1, -1}) {
                var terms = new TreeMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) terms.put(i, BigInteger.valueOf(sign));
                rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(sign * n / 2)));
            }
            for (int i = 0; i < n; i++) {
                int scale = i % 2 == 0 ? 5 : -3;
                var terms = new TreeMap<Integer, BigInteger>();
                for (int j = 0; j < n; j++) terms.put(ids.get(j), BigInteger.valueOf(scale + (i == j ? 1 : 0)));
                rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(scale * (n / 2) + i % 2)));
            }
            Collections.shuffle(rows, random);
            var lo = new BigInteger[n]; var hi = new BigInteger[n];
            Arrays.fill(lo, BigInteger.ZERO); Arrays.fill(hi, BigInteger.valueOf(100));
            var budget = new PlanningBudget(0, 40_000_000, 128L << 20, () -> false, System::nanoTime);
            var result = CountModelReplay.solve("main-counts", rows, lo, hi, budget, 40_000_000);
            check(result.counts() != null && !result.infeasible(), "Portfolio failed shared equality order " + order);
            for (var value : result.counts()) check(value.signum() >= 0 && value.compareTo(BigInteger.valueOf(100)) <= 0, "Invalid recovered domain");
            for (var row : rows) {
                BigInteger sum = BigInteger.ZERO;
                for (var term : row.terms().entrySet()) sum = sum.add(term.getValue().multiply(result.counts()[term.getKey()]));
                check(sum.compareTo(row.upper()) <= 0, "Invalid recovered row");
            }
            check(budget.reservedBytes() == 0, "Portfolio memory leak");
            // Subtract the signed multiple of sum(x) = n/2 from each dense
            // inequality. The n upper bounds sum to n/2, so every one is tight.
            var unique = new BigInteger[n];
            for (int i = 0; i < n; i++) unique[ids.get(i)] = BigInteger.valueOf(i % 2);
            check(Arrays.equals(result.counts(), unique), "Wrong coordinate recovery " + order);
            checkSparseView(rows, lo, hi, unique);
        }
        System.out.println("Sparse equality main-counts: three recipe permutations, primitive execution and sparse proof checks passed");
    }

    // The portfolio may return the verified integer solution before compiling a
    // second view. Exercise the production compiler separately on the same rows.
    private static void checkSparseView(List<ExactLinearProgram.Constraint> rows,
                                        BigInteger[] lo, BigInteger[] hi, BigInteger[] unique) {
        var budget = new PlanningBudget(0, 40_000_000, 128L << 20, () -> false, System::nanoTime);
        var journal = new CountProof.Journal(8L << 20);
        budget.proofJournal(journal);
        try (var models = CountModelViews.create(rows, lo, hi, budget)) {
            check(models != null, "Compiler rejected original model");
            models.compileLight();
            var sparse = models.available().stream().filter(v -> v.name().equals("sparse_equalities"))
                    .findFirst().orElseThrow(() -> new AssertionError("Missing sparse equality view"));
            check(sparse.semantics() == CountModelViews.Semantics.EQUIVALENT, "Wrong view scope");
            check(Arrays.equals(sparse.lower(), lo) && Arrays.equals(sparse.upper(), hi), "Changed domains");
            var expected = new HashSet<ExactLinearProgram.Constraint>();
            for (var row : rows) {
                if (row.terms().values().stream().allMatch(v -> v.abs().equals(BigInteger.ONE))) expected.add(row);
            }
            check(expected.size() == 2, "Missing equality pair");
            for (int i = 0; i < unique.length; i++)
                expected.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), unique[i]));
            check(sparse.rows().size() == expected.size() && expected.equals(new HashSet<>(sparse.rows())),
                    "Did not recover the equality pair and all single-column bounds");
            check(Arrays.equals(models.restoreAndCheck(sparse, unique), unique), "Lost original coordinates");
            check(journal.derivations().size() == 1, "Missing or duplicated sparse proof");
            var proof = journal.derivations().get(0);
            check(proof.axioms().equals(rows.stream().map(CountProof::row).toList()), "Changed premises");
            check(CountProof.verify(proof, 2_000_000) == CountProof.Verdict.VERIFIED, "Invalid sparse proof");
            var proved = new HashSet<>(proof.axioms());
            proof.steps().forEach(step -> proved.add(step.consequence()));
            for (var row : sparse.rows()) check(proved.contains(CountProof.row(row)), "Unproved sparse row");
        }
        check(budget.reservedBytes() == 0, "Sparsification memory leak");
    }

    private static void check(boolean value, String message) { if (!value) throw new AssertionError(message); }
}
