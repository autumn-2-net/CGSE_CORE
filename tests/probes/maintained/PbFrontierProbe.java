// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from PbFrontierProbe-9b1b82956888. The untouched source is in probes/java.
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

public class PbFrontierProbe {
    static long checks;
    static BigInteger z(long x) {
        return BigInteger.valueOf(x);
    }
    static void ok(boolean x, String message) {
        checks++;
        if (!x)
            throw new AssertionError(message);
    }
    static PlanningBudget budget() {
        return new PlanningBudget(0, 100_000_000, 512L << 20, () -> false, System::nanoTime);
    }
    static boolean holds(List<ExactLinearProgram.Constraint> rows, BigInteger[] x) {
        for (var row : rows) {
            BigInteger total = z(0);
            for (var t : row.terms().entrySet()) total = total.add(t.getValue().multiply(x[t.getKey()]));
            if (total.compareTo(row.upper()) > 0)
                return false;
        }
        return true;
    }
    static boolean feasible(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi,
                            BigInteger[] point) {
        if (point.length != lo.length) return false;
        for (int i = 0; i < lo.length; i++)
            if (point[i].compareTo(lo[i]) < 0 || point[i].compareTo(hi[i]) > 0) return false;
        return holds(rows, point);
    }
    static boolean oracle(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi) {
        for (int mask = 0; mask < (1 << lo.length); mask++) {
            BigInteger[] x = lo.clone();
            for (int i = 0; i < x.length; i++)
                if ((mask & (1 << i)) != 0)
                    x[i] = hi[i];
            if (holds(rows, x))
                return true;
        }
        return false;
    }
    static void randomModels() {
        Random r = new Random(3404103);
        long oldWork = 0, newWork = 0;
        int sat = 0, unsat = 0;
        long proofs = 0, weighted = 0;
        for (int run = 0; run < 4000; run++) {
            int n = 3 + r.nextInt(7);
            BigInteger[] lo = new BigInteger[n], hi = new BigInteger[n], planted = new BigInteger[n];
            for (int i = 0; i < n; i++) {
                lo[i] = z(r.nextInt(9) - 4);
                hi[i] = lo[i].add(z(r.nextInt(10) == 0 ? 0 : 1));
                planted[i] = r.nextBoolean() ? lo[i] : hi[i];
            }
            List<ExactLinearProgram.Constraint> rows = new ArrayList<>();
            for (int j = 0, m = 3 + r.nextInt(30); j < m; j++) {
                Map<Integer, BigInteger> terms = new LinkedHashMap<>();
                BigInteger limit = z(0);
                for (int i = 0; i < n; i++)
                    if (r.nextInt(4) != 0) {
                        BigInteger c = z(r.nextInt(41) - 20);
                        if (run % 13 == 0)
                            c = c.shiftLeft(130).add(z(r.nextInt(3) - 1));
                        if (c.signum() != 0) {
                            terms.put(i, c);
                            limit = limit.add(c.multiply(planted[i]));
                        }
                    }
                limit = limit.add(z(r.nextInt(7) - (run % 2 == 0 ? 0 : 3)));
                rows.add(new ExactLinearProgram.Constraint(terms, limit));
            }
            boolean possible = oracle(rows, lo, hi);
            var before = budget();
            var after = budget();
            var oldJournal = new CountProof.Journal(32L << 20);
            var journal = new CountProof.Journal(32L << 20);
            before.proofJournal(oldJournal);
            after.proofJournal(journal);
            try (var old = new BaselineCountCdcl(rows, lo, hi, before, 8_000_000);
                    var now = new CountCdcl(rows, lo, hi, after)) {
                while (!old.step()) {
                }
                while (!now.step()) {
                }
                BigInteger[] a = old.counts(), b = now.counts();
                ok((a == null) == (b == null), "existence changed");
                if (a != null)
                    ok(feasible(rows, lo, hi, a), "baseline witness violates original");
                ok(old.infeasible() == now.infeasible(), "status changed");
                ok((b != null) == possible, "oracle SAT mismatch");
                ok(now.infeasible() == !possible, "oracle UNSAT mismatch");
                if (b != null) {
                    sat++;
                    ok(feasible(rows, lo, hi, b), "witness violates original");
                } else
                    unsat++;
                // Every learned no-good must exclude only infeasible points, whatever the branch order.
                for (var conflict : now.learnedConflicts()) {
                    for (int mask = 0; mask < (1 << n); mask++) {
                        var point = lo.clone();
                        for (int i = 0; i < n; i++)
                            if ((mask & (1 << i)) != 0)
                                point[i] = hi[i];
                        ok(!holds(conflict.assumptions(), point) || !holds(rows, point),
                                "learned conflict excluded a witness");
                    }
                }
            }
            ok(!oldJournal.truncated() && !journal.truncated(), "random model journal incomplete");
            for (var p : oldJournal.entries())
                ok(CountProof.verify(p, 8_000_000) == CountProof.Verdict.VERIFIED, "invalid baseline clause");
            for (var p : oldJournal.derivations())
                ok(CountProof.verify(p, 8_000_000) == CountProof.Verdict.VERIFIED, "invalid baseline derivation");
            for (var p : journal.entries()) {
                proofs++;
                ok(CountProof.verify(p, 8_000_000) == CountProof.Verdict.VERIFIED,
                        "invalid independent clause proof");
            }
            for (var p : journal.derivations()) {
                weighted++;
                ok(CountProof.verify(p, 8_000_000) == CountProof.Verdict.VERIFIED, "invalid independent PB proof");
            }
            ok(before.reservedBytes() == 0 && after.reservedBytes() == 0, "random-model memory leak");
            oldWork += before.nodes();
            newWork += after.nodes();
        }
        System.out.println("random={\"cases\":4000,\"sat\":" + sat + ",\"unsat\":" + unsat + ",\"proofs\":" + proofs
                + ",\"weighted\":" + weighted + ",\"beforeWork\":" + oldWork + ",\"afterWork\":" + newWork + "}");
    }
    // In the historical weighted row all heavy columns must be zero. Fixing
    // a prefix of the light columns to one leaves a full box on the suffix.
    // Intersect each forbidden conjunction with that box to check its reason.
    private static void checkClause(CountConflict conflict, int n, int prefix) {
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            low[i] = z(i >= n / 2 && i < n / 2 + prefix ? 1 : 0);
            high[i] = z(i >= n / 2 ? 1 : 0);
        }
        for (var bound : conflict.assumptions()) {
            ok(bound.terms().size() == 1, "expected endpoint literal");
            var literal = bound.terms().entrySet().iterator().next();
            ok(literal.getValue().abs().equals(z(1)), "non-unit literal");
            int id = literal.getKey();
            if (literal.getValue().signum() > 0) high[id] = high[id].min(bound.upper());
            else low[id] = low[id].max(bound.upper().negate());
            if (low[id].compareTo(high[id]) > 0) return;
        }
        throw new AssertionError("learned clause excludes feasible prefix extension");
    }

    private static List<ExactLinearProgram.Constraint> prefixRows(int n, int prefix) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) terms.put(i, z(i < n / 2 ? 10000 : 1));
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        rows.add(new ExactLinearProgram.Constraint(terms, z(n / 2)));
        for (int i = 0; i < prefix; i++) {
            int light = n / 2 + i;
            int next = n / 2 + (i + 1) % (n / 2);
            // Either value of the next column implies light=1. A trial at
            // light=0 needs both implications to discover the contradiction.
            rows.add(new ExactLinearProgram.Constraint(Map.of(light, z(-1), next, z(1)), z(0)));
            rows.add(new ExactLinearProgram.Constraint(Map.of(light, z(-1), next, z(-1)), z(-1)));
            // Pair with heavy columns (already zero) to supply competing
            // polarity hints without restricting any valid assignment.
            for (int j = 0; j < 3; j++)
                rows.add(new ExactLinearProgram.Constraint(Map.of(light, z(1), (i + j) % (n / 2), z(1)), z(1)));
        }
        return rows;
    }

    static void incremental() {
        long oldWork = 0, newWork = 0, checkedClauses = 0;
        for (int n : new int[]{64, 128, 256}) {
            var lo = new BigInteger[n];
            var hi = new BigInteger[n];
            Arrays.fill(lo, z(0));
            Arrays.fill(hi, z(1));
            for (int round = 0; round < 32; round++) {
                int prefix = n / 2 - round % 11;
                var rows = prefixRows(n, prefix);
                var before = budget();
                var after = budget();
                var oldJournal = new CountProof.Journal(32L << 20);
                var journal = new CountProof.Journal(32L << 20);
                before.proofJournal(oldJournal);
                after.proofJournal(journal);
                try (var old = new BaselineCountCdcl(rows, lo, hi, before, 8_000_000);
                     var now = new CountCdcl(rows, lo, hi, after)) {
                    while (!old.step()) {}
                    while (!now.step()) {}
                    ok(!old.infeasible() && !now.infeasible(), "prefix rejected");
                    ok(old.counts() != null && now.counts() != null, "lost prefix witness");
                    for (var point : List.of(old.counts(), now.counts())) {
                        ok(feasible(rows, lo, hi, point), "invalid weighted solution");
                        for (int i = 0; i < n / 2; i++) ok(point[i].equals(z(0)), "heavy column escaped");
                        for (int i = n / 2; i < n / 2 + prefix; i++) ok(point[i].equals(z(1)), "lost prefix");
                    }
                    for (var conflict : now.learnedConflicts()) {
                        checkClause(conflict, n, prefix);
                        checkedClauses++;
                    }
                }
                for (var log : List.of(oldJournal, journal)) {
                    ok(!log.truncated(), "weighted journal incomplete");
                    for (var p : log.entries())
                        ok(CountProof.verify(p, 8_000_000) == CountProof.Verdict.VERIFIED, "prefix clause proof");
                    for (var p : log.derivations())
                        ok(CountProof.verify(p, 8_000_000) == CountProof.Verdict.VERIFIED, "prefix PB proof");
                }
                ok(before.reservedBytes() == 0 && after.reservedBytes() == 0, "prefix leak");
                oldWork += before.nodes();
                newWork += after.nodes();
            }
        }
        System.out.printf("prefixes=96 clauses=%d beforeWork=%d afterWork=%d%n", checkedClauses, oldWork, newWork);
    }

    public static void main(String[] args) {
        incremental();
        randomModels();
        System.out.println("PASS checks=" + checks);
    }
}
