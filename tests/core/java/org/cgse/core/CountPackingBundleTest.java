// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Packed summaries can be weaker than the original resource requirements. */
public final class CountPackingBundleTest {
    public static void main(String[] args) {
        verify(0, false, 512);
        verify(1, false, 512);
        verify(2, false, 512);
        verify(1, true, 512);
        verify(2, false, 1L << 40);
        tightMember(false);
        tightMember(true);
        boundaries();
        System.out.println("Integer resource bundles: exact and conditional projections, original cut replay, rejection, cancellation and memory passed");
    }

    // Mode 0: redundant pair. Mode 1: half the load errors have each sign.
    // Mode 2: a projected integer plan exists but the full problem is infeasible.
    private static CountModelViews.View model(int mode, boolean units, long scale) {
        var low = new BigInteger[64];
        var high = new BigInteger[64];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ZERO);
        low[63] = high[63] = ONE;
        var a = new TreeMap<Integer, BigInteger>();
        var b = new TreeMap<Integer, BigInteger>();
        var demand = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < 8; i++) {
            int item = 10 + (i & 3);
            int delta = i < 4 || mode == 2 ? 1 : -1;
            high[i] = units && i < 7 ? valueOf(3) : ONE;
            a.put(i, valueOf(item * scale + delta));
            b.put(i, valueOf(item * scale - delta));
            demand.put(i, valueOf(-item));
        }
        // The original row constants and their coordinates must survive
        // compression. A price for the one projected row uses both sources.
        a.put(63, valueOf(17));
        b.put(63, valueOf(31));
        demand.put(63, valueOf(-5));
        long bound = scale * 46 + (mode == 0 ? 4 : 0);
        var rows = List.of(new Constraint(a, valueOf(bound + 17)), new Constraint(demand, valueOf(-51)),
                new Constraint(b, valueOf(bound + 31)));
        return new CountModelViews.View("integer-bundles", rows, low, high,
                new CountModelViews.Shape(64, 27, 45, 8), null, CountModelViews.Semantics.EQUIVALENT, null);
    }

    private static CountPackingStructure open(CountModelViews.View v, PlanningBudget b) {
        return CountPackingChecks.structure(v, new CountModelViews.Domains(v.lower(), v.upper(), 0), b);
    }

    private static void verify(int mode, boolean units, long scale) {
        var v = model(mode, units, scale);
        var b = new PlanningBudget(0, 8_000_000, 8L << 20, () -> false, System::nanoTime);
        try (var s = open(v, b)) {
            check(s != null && s.matrix.length == 1 && s.rhs[0] == 46, "Expected a primitive resource");
            BigInteger[] point = v.lower().clone();
            int legal = 0, relaxedOnly = 0;
            for (int mask = 0; mask < (units ? 32768 : 256); mask++) {
                long amount = 0;
                int cursor = mask;
                for (int i = 0; i < 8; i++) {
                    int width = v.upper()[i].intValueExact();
                    int count = cursor % (1 + width);
                    cursor /= 1 + width;
                    point[i] = valueOf(count);
                    int value = 10 + (i & 3);
                    check(s.matrix[0][i] == (long) value * width, "Integer coefficient was truncated");
                    amount += (long) value * count;
                }
                boolean full = v.rows().stream().allMatch(r -> accepts(r, point));
                check(s.accepts(point) == full, "Relaxed solution bypassed an original row");
                if (full) {
                    legal++;
                    check(amount == 46, "Lost an original point");
                } else if (amount == 46) relaxedOnly++;
            }
            check((mode == 0) == (relaxedOnly == 0) && (mode == 2) == (legal == 0),
                    "Independent enumeration failed to exercise the intended scope");
            double quote = 2.0 * scale;
            var cut = s.explain(new double[]{quote});
            check(cut.parents().size() == 3 && cut.parents().values().stream().allMatch(valueOf(65536)::equals),
                    "Price reconstruction did not lift all original rows");
            check(proof(v, cut, cut.parents()) == CountProof.Verdict.VERIFIED, "Unverified explanation");
            var incomplete = new TreeMap<>(cut.parents());
            incomplete.remove(2);
            check(proof(v, cut, incomplete) == CountProof.Verdict.INVALID, "Missing parent admitted");
            if (mode == 2 && !units && scale == 512) {
                try (var core = CountPackingChecks.start(s, b)) {
                    check(core != null, "Missing relaxation engine");
                    CountFrontierChecks.finish(b, 128, core::step);
                    check(core.counts() == null, "Invalid projected assignment escaped");
                }
            }
        }
        check(b.reservedBytes() == 0, "Projection leaked");
    }

    // The average capacity permits weight 5, but the tight member
    // limits every integer point to 4. Check both Boolean and shifted
    // columns and verify the independent cut in original coordinates.
    private static void tightMember(boolean shifted) {
        BigInteger origin = shifted ? ONE.shiftLeft(80) : ZERO;
        var low = new BigInteger[]{origin, ZERO, ZERO, ZERO};
        var high = new BigInteger[]{origin.add(shifted ? TWO : ONE), ONE, ONE, ONE};
        var terms = new TreeMap<Integer, BigInteger>();
        var profit = new TreeMap<Integer, BigInteger>();
        for (int i = 0; i < 4; i++) {
            terms.put(i, valueOf(1000L * (i + 1)));
            profit.put(i, valueOf(-i - 1));
        }
        var bound = origin.multiply(valueOf(1000)).add(valueOf(5000));
        var rows = List.of(new Constraint(terms, bound.subtract(ONE)),
                new Constraint(terms, bound.add(ONE)), new Constraint(profit, origin.negate().subtract(valueOf(4))));
        var budget = new PlanningBudget(0, 500_000, 1L << 20, () -> false, System::nanoTime);
        try (var models = CountModelViews.create(rows, low, high, budget)) {
            var view = models.available().get(0);
            var s = models.packingStructure(view);
            check(s != null && s.rhs.length == 1, "Missing integer capacity");
            int legal = 0;
            for (int mask = 0; mask < 8; mask++) for (int k = 0; k <= (shifted ? 2 : 1); k++) {
                var point = low.clone();
                point[0] = origin.add(valueOf(k));
                for (int j = 1; j < 4; j++) if ((mask & 1 << (j - 1)) != 0) point[j] = ONE;
                long projected = 0;
                for (int j = 0; j < s.columns.length; j++) {
                    int id = s.columns[j];
                    long weight = s.matrix[0][j] / (s.span == null ? 1 : s.span[j]);
                    projected += weight * point[id].subtract(low[id]).longValueExact();
                }
                boolean accepted = accepts(rows.get(0), point) && accepts(rows.get(1), point);
                check(accepted == (projected <= s.rhs[0]), "Lost a member bound");
                if (accepted && accepts(rows.get(2), point)) legal++;
            }
            check(legal > 0, "Missing original plan");
            var cut = s.explain(new double[]{2000});
            check(proof(view, cut, cut.parents()) == CountProof.Verdict.VERIFIED, "Invalid lifted cut");
        }
        check(budget.reservedBytes() == 0, "Bundle retained a closed request");
    }

    private static CountProof.Verdict proof(CountModelViews.View v, CountLpLearning.Cut cut, Map<Integer, BigInteger> parents) {
        return CountProof.verify(new CountProof.Derivation("multipliers", v.lower().length,
                v.rows().stream().map(CountProof::row).toList(),
                List.of(new CountProof.Combination(parents, cut.divisor(), CountProof.row(cut.row())))), 100_000);
    }

    private static boolean accepts(Constraint c, BigInteger[] p) {
        BigInteger left = ZERO;
        for (var t : c.terms().entrySet()) left = left.add(p[t.getKey()].multiply(t.getValue()));
        return left.compareTo(c.upper()) <= 0;
    }

    private static void boundaries() {
        var v = model(0, false, 512);
        var full = new PlanningBudget(0, 1_000_000, 1L << 20, () -> false, System::nanoTime);
        try (var s = open(v, full)) {
            check(s != null && s.matrix.length == 1, "Unexpected full workspace");
        }
        var lean = new PlanningBudget(0, 1_000_000, full.peakBytes() - 1, () -> false, System::nanoTime);
        try (var s = open(v, lean)) {
            check(s != null && s.matrix.length == 2, "Refused optional storage must preserve the original rows");
        }
        check(lean.reservedBytes() == 0, "Temporary memory leaked");
        for (int stop = 1; stop <= 160; stop++) {
            int[] left = {stop};
            var b = new PlanningBudget(0, 1_000_000, 1L << 20, () -> --left[0] == 0, System::nanoTime);
            try (var ignored = open(v, b)) {
                if (left[0] > 0) break;
                throw new AssertionError("Ignored cancellation");
            } catch (CancellationException expected) {
                check(b.reservedBytes() == 0, "Cancellation leaked");
            }
        }
    }

    private static void check(boolean valid, String reason) {
        if (!valid) throw new AssertionError(reason);
    }
}
