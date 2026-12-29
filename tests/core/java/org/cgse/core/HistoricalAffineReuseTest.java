// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Migrated from AffineReuseProbe-d50ff58d6c07; immutable original remains under tests/probes.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** The fixed historical draw order includes paired runs with wide signed offsets. */
public final class HistoricalAffineReuseTest {
    private static int oldSolved, newSolved, regressions, projections;
    private static long checks;

    private static void check(boolean value, String message) {
        checks++;
        if (!value) throw new AssertionError(message);
    }

    private static BigInteger b(long n) { return BigInteger.valueOf(n); }

    private static BigInteger dot(Map<Integer, BigInteger> terms, BigInteger[] vector) {
        BigInteger result = BigInteger.ZERO;
        for (var term : terms.entrySet()) result = result.add(term.getValue().multiply(vector[term.getKey()]));
        return result;
    }

    private static void compareProjection(CountLatticeBasis basis, BigInteger[] lo, BigInteger[] hi, int attempt) {
        var point = basis.point;
        var vectors = basis.columns;
        int size = vectors.size();
        var orth = new ExactRational[size][];
        var mu = new ExactRational[size][size];
        var norms = new ExactRational[size];
        // Classical Gram-Schmidt reconstructed from the dense columns is
        // independent of the sparse, incrementally maintained LDL factors.
        for (int j = 0; j < size; j++) {
            Arrays.fill(mu[j], ExactRational.ZERO);
            orth[j] = Arrays.stream(vectors.get(j)).map(ExactRational::of).toArray(ExactRational[]::new);
            for (int k = 0; k < j; k++) {
                var product = ExactRational.ZERO;
                for (int i = 0; i < point.length; i++)
                    product = product.add(ExactRational.of(vectors.get(j)[i]).multiply(orth[k][i]));
                mu[j][k] = product.divide(norms[k]);
                for (int i = 0; i < point.length; i++)
                    orth[j][i] = orth[j][i].subtract(mu[j][k].multiply(orth[k][i]));
            }
            norms[j] = ExactRational.ZERO;
            for (var value : orth[j]) norms[j] = norms[j].add(value.multiply(value));
        }
        check(Arrays.deepEquals(basis.mu, mu), "Gram coefficients differ from exact reconstruction");
        check(Arrays.equals(basis.norms, norms), "Gram norms differ from exact reconstruction");
        var expected = point.clone();
        var residual = new ExactRational[point.length];
        for (int i = 0; i < point.length; i++) {
            int fraction = attempt == 0 ? 8 : attempt == 8 ? 0 : 2 + Math.floorMod(i * 7 + attempt * 5, 13);
            var target = ExactRational.of(lo[i]).add(
                    new ExactRational(hi[i].subtract(lo[i]).multiply(b(fraction)), b(16)));
            residual[i] = target.subtract(ExactRational.of(point[i]));
        }
        var actual = basis.nearest(residual.clone());
        for (int j = size - 1; j >= 0; j--) {
            var value = ExactRational.ZERO;
            for (int i = 0; i < point.length; i++) value = value.add(residual[i].multiply(orth[j][i]));
            var q = value.divide(norms[j]).add(new ExactRational(BigInteger.ONE, BigInteger.TWO)).floor();
            for (int i = 0; i < point.length; i++) {
                var change = vectors.get(j)[i].multiply(q);
                expected[i] = expected[i].add(change);
                residual[i] = residual[i].subtract(ExactRational.of(change));
            }
        }
        check(Arrays.equals(actual, expected), "Babai factorization projection differs");
        projections++;
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 50_000_000, 256L << 20, () -> false, System::nanoTime);
    }

    private static void randomized(boolean largeOffsets) {
        var random = new Random(9418831);
        int before = projections;
        for (int sample = 0; sample < 1200; sample++) {
            int n = 3 + random.nextInt(16);
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            var witness = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = b(random.nextInt(5) - 2);
                if (largeOffsets && sample % 4 == 0)
                    lo[i] = lo[i].add(BigInteger.ONE.shiftLeft(70 + sample % 70).multiply(b(i % 2 == 0 ? 1 : -1)));
                hi[i] = lo[i].add(b(3 + random.nextInt(6)));
                witness[i] = lo[i].add(b(random.nextInt(hi[i].subtract(lo[i]).intValue() + 1)));
            }
            var rows = new ArrayList<ExactLinearProgram.Constraint>();
            for (int k = 0; k < Math.max(2, n / 2); k++) {
                var terms = new LinkedHashMap<Integer, BigInteger>();
                for (int i = 0; i < n; i++) if (random.nextInt(4) != 0) {
                    int a = random.nextInt(13) - 6;
                    if (a != 0) terms.put(i, b(a));
                }
                var rhs = dot(terms, witness);
                rows.add(new ExactLinearProgram.Constraint(terms, rhs));
                var reverse = new LinkedHashMap<Integer, BigInteger>();
                terms.forEach((i, a) -> reverse.put(i, a.negate()));
                rows.add(new ExactLinearProgram.Constraint(reverse, rhs.negate()));
            }
            Collections.shuffle(rows, random);
            var reference = budget();
            BigInteger[] oldValue;
            try (var original = new HistoricalReferenceAffineLattice(rows, lo, hi, reference)) {
                while (!original.step()) {}
                oldValue = original.counts();
                if (oldValue != null) oldSolved++;
            }
            check(reference.reservedBytes() == 0, "Reference memory");
            var candidate = budget();
            try (var current = new CountAffineLattice(rows, lo, hi, candidate)) {
                var kernel = new CountSparseAffineTest.Kernel(rows);
                int target = 0;
                while (!current.step()) {
                    var basis = current.lattice;
                    kernel.audit(basis);
                    if (basis.projected() && !current.recovering())
                        compareProjection(basis, lo, hi, target++ % 9);
                }
                checks += kernel.checks;
                var value = current.counts();
                if (value != null) {
                    newSolved++;
                    for (int i = 0; i < n; i++)
                        check(value[i].compareTo(lo[i]) >= 0 && value[i].compareTo(hi[i]) <= 0, "Domain");
                    for (var row : rows)
                        check(dot(row.terms(), value).compareTo(row.upper()) <= 0, "Exact original row");
                } else if (oldValue != null) regressions++;
            }
            check(candidate.reservedBytes() == 0, "Candidate memory");
        }
        System.out.println("oldSolved=" + oldSolved + " newSolved=" + newSolved + " regressions=" + regressions
                + " projections=" + projections + " checks=" + checks);
        check(projections > before, "No exact projections observed");
        check(regressions == 0, "Direct algorithm feasible regressions");
    }

    public static void main(String[] args) {
        randomized(false);
        randomized(true);
    }
}
