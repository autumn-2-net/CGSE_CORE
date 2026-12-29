// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** A verified separator proof in a stride-equivalent plate recipe model must survive its owner. */
public final class CountStrideReceiptTest {
    private static BigInteger z(int n) { return BigInteger.valueOf(n); }
    private static ExactLinearProgram.Constraint row(int a, int b, int c, int d) {
        var terms = new LinkedHashMap<Integer, BigInteger>();
        terms.put(0, z(a));
        if (b != 0) terms.put(1, z(b));
        if (c != 0) terms.put(2, z(c));
        return new ExactLinearProgram.Constraint(terms, z(d));
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "proof journal positive decline proofold".split(" ") : args) sample(mode);
        System.out.println("CountStrideReceiptTest PASS");
    }

    private static void sample(String mode) {
        boolean positive = mode.contains("positive");
        boolean decline = mode.contains("decline");
        int limit = positive ? 12 : 11;
        var rows = List.of(row(1, 12, 12, 36), row(-1, -12, -12, -36),
                row(-1, 0, 0, -1), row(1, 0, 0, limit));
        var low = new BigInteger[]{z(0), z(0), z(0)};
        var high = new BigInteger[]{z(36), z(3), z(3)};
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20,
                () -> false, System::nanoTime, !mode.contains("old"));
        if (mode.contains("journal")) b.proofJournal(new CountProof.Journal(8L << 20));
        try (var reduction = new CountReduction(rows, low, high, b);
             var views = CountModelViews.create(rows, low, high, b);
             var owner = new CountViewSearch(views, b)) {
            reduction.retainStrideView();
            while (!reduction.step()) {}
            if (reduction.infeasible() || reduction.stride() == null) throw new AssertionError(b.diagnostics());
            views.addReduced(reduction);
            var stride = views.available().stream().filter(v -> v.name().equals("stride")).findFirst().orElseThrow();
            if (stride.semantics() != CountModelViews.Semantics.EQUIVALENT)
                throw new AssertionError("a restricted view would invalidate the fixture");
            // Exercise the exact equivalent view directly. The portfolio may
            // legitimately pick a different first engine on the next run.
            long held = decline ? b.availableBytes() : 0;
            if (held != 0) b.reserve(held);
            try (var separator = new CountSeparator(stride.rows(), stride.lower(), stride.upper(), b)) {
                CountFrontierChecks.finish(b, 1, separator::step);
                if (decline) {
                    if (separator.infeasible() || separator.counts() != null)
                        throw new AssertionError("memory refusal produced a conclusion");
                    return;
                }
                var point = separator.counts() == null ? null : views.restoreAndCheck(stride, separator.counts());
                check(point, separator.infeasible(), positive);
            } finally {
                if (held != 0) b.release(held);
            }
            if (b.proofJournal() != null && b.proofJournal().entries().stream().noneMatch(p ->
                    p.closed() && CountProof.verify(p, 1_000_000) == CountProof.Verdict.VERIFIED))
                throw new AssertionError("missing independent separator proof");
            owner.resume();
            do {
                CountFrontierChecks.finish(b, 7, owner::step);
                if (owner.counts() != null || owner.infeasible() || !owner.resumable()) break;
                owner.resume();
            } while (true);
            check(owner.counts(), owner.infeasible(), positive);
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
    private static void check(BigInteger[] x, boolean infeasible, boolean positive) {
        // x + 12y + 12z = 36 forces x divisible by twelve.
        if (!positive) {
            if (!infeasible || x != null) throw new AssertionError("no multiple lies in [1, 11]");
        } else if (infeasible || x == null || !z(12).equals(x[0]) ||
                !z(2).equals(x[1].add(x[2])) || x[1].signum() < 0 || x[2].signum() < 0)
            throw new AssertionError("lost feasible original allocation");
    }
}
