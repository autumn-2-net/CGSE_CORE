// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Verify the declared-box bound, including the implied extra gross row. */
public final class CountPackingCornerTest {
    public static void main(String[] args) {
        var rows = new ArrayList<Constraint>();
        // x0 - 2*x63 <= -1 implies the gross bound. x0=x63=1 satisfies both.
        rows.add(new Constraint(Map.of(63, TWO.negate()), ONE.negate()));
        rows.add(new Constraint(Map.of(0, ONE, 63, TWO.negate()), ONE.negate()));
        for (int i = 1; i <= 32; i++)
            rows.add(new Constraint(Map.of(0, ONE.negate(), i, ONE.negate()), ONE.negate()));
        var lo = new BigInteger[64];
        var hi = new BigInteger[64];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var x = lo.clone();
        x[0] = x[63] = x[40] = ONE;
        var b = new PlanningBudget(0, 524288, 16L << 20, () -> false, System::nanoTime);
        try (var owner = CountModelViews.create(rows, lo, hi, b)) {
            var structure = owner.packingStructure(owner.original());
            check(structure != null && structure.matrix.length == 32 && structure.accepts(x),
                    "The gross exception can require 34 rows");
        }
        rows.add(new Constraint(Map.of(40, ONE.negate()), ONE.negate()));
        try (var owner = CountModelViews.create(rows, lo, hi, b)) {
            var view = owner.original();
            long ticks = b.threadTicks();
            check(owner.packingStructure(view) == null && ticks == b.threadTicks(),
                    "A 35-row conflict with zero must not build a matrix");
            // This is not a proof of infeasibility. The independent point
            // still satisfies all rows. Fixing x40 makes one row redundant.
            var fixed = lo.clone();
            fixed[40] = ONE;
            var narrowed = new CountModelViews.Domains(fixed, hi, 1);
            try (var packed = CountPackingStructure.create(view, narrowed, b)) {
                check(packed != null && packed.accepts(x), "Wrong box reused after a domain change");
            }
        }
        lo[40] = ONE;
        try (var owner = CountModelViews.create(rows, lo, hi, b)) {
            var packed = owner.packingStructure(owner.original());
            check(packed != null && packed.accepts(x), "Zero corner was outside this box");
        }
        check(b.reservedBytes() == 0, "Leaked packing workspace");
        System.out.println("Declared packing capacity, gross exception and narrowed-domain witness passed");
    }

    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}
