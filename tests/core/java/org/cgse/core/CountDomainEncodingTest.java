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
            // 2021 * 4 * 8 translated terms plus 64 * 7 * 2 implication terms.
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

    private static void domainAlternatives(CountCdcl.Branching branch, boolean wide, boolean lazy) {
        var b = new PlanningBudget(0, 20_000, 1L << 20, () -> false, System::nanoTime);
        if (!lazy) b.disableAlgorithms(Set.of("count_domain_lazy"));
        b.enableAlgorithmMetrics();
        var endpoint = wide ? ONE.shiftLeft(60) : ONE;
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), endpoint.negate()));
        try (var search = new CountDomainSearch(rows, new BigInteger[]{ZERO}, new BigInteger[]{endpoint}, b, branch)) {
            CountFrontierChecks.finish(b, 1, search::step);
            boolean usedLazy = wide && lazy && branch == CountCdcl.Branching.ACTIVITY;
            boolean supported = !wide || usedLazy;
            if (search.infeasible() || (supported ? !Arrays.equals(search.counts(), new BigInteger[]{endpoint}) :
                    search.counts() != null) || b.algorithmMetrics().algorithms().containsKey("count_domain_lazy") != usedLazy)
                throw new AssertionError("Unrequested lazy solver or lost point " + branch);
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Retained compact domain");
    }

    private static void releaseBeforeSymmetry(boolean enabled) {
        var b = new PlanningBudget(0, 20_000, 1L << 20, () -> false, System::nanoTime);
        if (!enabled) b.disableAlgorithms(Set.of("count_domain_symmetry"));
        b.enableAlgorithmMetrics();
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE, 1, ONE, 2, ONE, 3, ONE), ONE),
                new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), 1, ONE.negate(),
                        2, ONE.negate(), 3, ONE.negate()), ONE.negate()));
        var low = new BigInteger[]{ZERO, ZERO, ZERO, ZERO};
        var high = new BigInteger[]{ONE, ONE, ONE, ONE};
        try (var search = new CountDomainSearch(rows, low, high, b)) {
            // A peer takes just enough to prevent the PB allocation. Return
            // its lease when the optional symmetry service gains the CPU.
            long peer = b.availableBytes() - CountCdcl.workspace(low.length, rows.size(), 8) + 1;
            b.reserve(peer);
            try {
                while (!search.step()) {
                    if (peer > 0 && b.algorithmMetrics().algorithms().containsKey("count_domain_symmetry")) {
                        b.release(peer);
                        peer = 0;
                    }
                }
                var point = search.counts();
                if (search.infeasible() || (point != null) != enabled ||
                        b.algorithmMetrics().algorithms().containsKey("count_domain_symmetry") != enabled ||
                        point != null && !ONE.equals(Arrays.stream(point).reduce(ZERO, BigInteger::add)))
                    throw new AssertionError("Lost symmetry witness or widened its scope");
            } finally {
                b.release(peer);
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Retained literal matrix");
    }

    private static void interruptedPrefix() {
        // An admitted representation can be much larger than the prefix
        // materialized so far. A peer must be able to use that headroom.
        var b = new PlanningBudget(0, 100_000, 32L << 20, () -> false, System::nanoTime);
        b.disableAlgorithms(Set.of("count_domain_lazy"));
        var rows = List.of(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate()));
        try (var search = new CountDomainSearch(rows, new BigInteger[]{ZERO},
                new BigInteger[]{valueOf(8192)}, b)) {
            long tables = b.reservedBytes();
            if (CountFrontierChecks.visit(b, 64, search::step) || b.reservedBytes() <= tables)
                throw new AssertionError("Missing suspended literal prefix");
            long peer = b.availableBytes() - 256;
            if (peer < (28L << 20) || !b.tryReserveSpare(peer))
                throw new AssertionError("Unbuilt rows monopolized memory");
            try {
                CountFrontierChecks.finish(b, 8, search::step);
                if (search.counts() != null || search.infeasible() || b.reservedBytes() != peer)
                    throw new AssertionError("Denied extension retained a matrix, stole a lease or invented a result");
            } finally { b.release(peer); }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Retained interrupted prefix");
    }

    public static void main(String[] args) {
        interruptedPrefix();
        for (var branch : CountCdcl.Branching.values()) for (boolean wide : List.of(true, false))
            for (boolean lazy : List.of(true, false)) domainAlternatives(branch, wide, lazy);
        releaseBeforeSymmetry(false);
        releaseBeforeSymmetry(true);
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
