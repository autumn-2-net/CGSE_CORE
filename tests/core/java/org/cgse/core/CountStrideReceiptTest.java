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
            owner.resume(500_000);
            // Other tasks occupy the shared workspace while cheaper initial LCG arms try to enter.
            // Release it at the next natural handoff. The separator uses all columns and all rows.
            long held = b.availableBytes();
            if (!b.tryReserve(held)) throw new AssertionError();
            try {
                for (var view : views.available()) if (view.shape().cost() <= stride.shape().cost()) {
                    if (owner.step()) throw new AssertionError("missing separator arm " + b.diagnostics());
                }
                if (decline) owner.step();
            } finally { b.release(held); }
            if (!decline) {
                while (!b.diagnostics().contains("stride; engine=separator; slices=") && !owner.step()) {}
            }
            System.out.println(b.diagnostics());
            if (decline) {
                if (owner.infeasible() || owner.counts() != null) throw new AssertionError("declined arm is unknown");
                return;
            }
            if (!b.diagnostics().contains("stride; engine=separator; slices="))
                throw new AssertionError("missing stride closure");
            if (positive) {
                var x = owner.counts();
                if (owner.infeasible() || x == null || !z(12).equals(x[0]) ||
                        !z(2).equals(x[1].add(x[2])) || x[1].signum() < 0 || x[2].signum() < 0)
                    throw new AssertionError("lost feasible small-mill allocation");
                return;
            }
            if (!b.diagnostics().contains("exhaustive_infeasible")) throw new AssertionError("incomplete child");
            if (b.proofJournal() != null) {
                var proof = b.proofJournal().entries().stream()
                        .filter(p -> p.scope().equals("separator:exhaustive_infeasible")).findFirst().orElseThrow();
                if (!proof.closed() || CountProof.verify(proof, 1_000_000) != CountProof.Verdict.VERIFIED)
                    throw new AssertionError("unverified separator proof");
            }
            // x+12y+12z=36 forces x divisible by twelve. No multiple lies in [1,11].
            if (!owner.infeasible() || owner.counts() != null)
                throw new AssertionError("exact equivalent separator proof discarded");
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("leak " + b.reservedBytes());
        }
    }
}
