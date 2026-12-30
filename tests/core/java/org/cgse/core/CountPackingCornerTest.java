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
        checkBox(32, 64, 40);
        checkBox(62, 67, 65);
        checkBox(63, 67, 65);
        System.out.println("Declared packing capacity, gross exception and narrowed-domain witness passed");
    }

    private static void checkBox(int groups, int n, int extra) {
        int output = n - 1;
        var rows = new ArrayList<Constraint>();
        // x0 - 2*out <= -1 implies the gross bound. x0=out=1 satisfies both.
        rows.add(new Constraint(Map.of(output, TWO.negate()), ONE.negate()));
        rows.add(new Constraint(Map.of(0, ONE, output, TWO.negate()), ONE.negate()));
        for (int i = 1; i <= groups; i++)
            rows.add(new Constraint(Map.of(0, ONE.negate(), i, ONE.negate()), ONE.negate()));
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var x = lo.clone();
        x[0] = x[output] = x[extra] = ONE;
        var b = new PlanningBudget(0, 524288, 16L << 20, () -> false, System::nanoTime);
        var missing = x.clone();
        missing[extra] = ZERO;
        var alternate = x.clone();
        alternate[0] = ZERO;
        Arrays.fill(alternate, 1, groups + 1, ONE);
        var invalid = alternate.clone();
        invalid[groups] = ZERO;
        try (var owner = CountModelViews.create(rows, lo, hi, b)) {
            var structure = owner.packingStructure(owner.original());
            check(structure != null && structure.capacityRows.length == groups &&
                    structure.accepts(x) && structure.accepts(missing) && structure.accepts(alternate) &&
                    !structure.accepts(invalid), "Implied gross bound changed the declared box");
        }
        rows.add(new Constraint(Map.of(extra, ONE.negate()), ONE.negate()));
        try (var owner = CountModelViews.create(rows, lo, hi, b)) {
            var view = owner.original();
            long held = b.availableBytes();
            check(b.tryReserve(held), "Could not create workspace pressure");
            try {
                check(owner.packingStructure(view) == null && owner.packingOffer(view).retryBytes() > 0,
                        "No memory must leave the proposal pending");
            } finally {
                b.release(held);
            }
            var open = owner.packingStructure(view);
            // Active capacities and demand occupy one bit each. An unrepresentable
            // proposal cannot refute the original witness or the narrower domain.
            if (groups + 2 <= Long.SIZE) check(open != null, "Skipped a representable set of active rows");
            if (open != null) {
                check(open.accepts(x) && open.accepts(alternate) && !open.accepts(missing) && !open.accepts(invalid),
                        "Extra requirement or final capacity was ignored");
            }
            check(Arrays.equals(x, owner.restoreAndCheck(view, x)) &&
                    Arrays.equals(alternate, owner.restoreAndCheck(view, alternate)),
                    "Packing changed the original constraints");
            for (var bad : List.of(missing, invalid)) {
                try {
                    owner.restoreAndCheck(view, bad);
                    throw new AssertionError("Equivalent view failed to reject an invalid point");
                } catch (IllegalStateException expected) {}
            }
            long ticks = b.threadTicks();
            check(owner.packingStructure(view) == open && ticks == b.threadTicks(),
                    "Unchanged view rebuilt its descriptor");
            var fixed = lo.clone();
            fixed[extra] = ONE;
            var narrowed = new CountModelViews.Domains(fixed, hi, 1);
            try (var packed = CountPackingChecks.structure(view, narrowed, b)) {
                check(packed != null && packed.accepts(x) && packed.accepts(alternate) &&
                        !packed.accepts(missing) && !packed.accepts(invalid), "Wrong box reused after a domain change");
            }
        }
        lo[extra] = ONE;
        try (var owner = CountModelViews.create(rows, lo, hi, b)) {
            var packed = owner.packingStructure(owner.original());
            check(packed != null && packed.accepts(x) && !packed.accepts(missing), "Zero corner was outside this box");
        }
        check(b.reservedBytes() == 0, "Leaked packing workspace");
    }

    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}
