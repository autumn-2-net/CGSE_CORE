// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.concurrent.CancellationException;

import static java.math.BigInteger.*;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Compare the resumable incidence pass with independent admission and compilation. */
public final class CountShapeScanTest {
    public static void main(String[] args) {
        for (boolean reverse : List.of(false, true)) {
            for (boolean bounded : List.of(false, true)) {
                for (boolean weighted : List.of(false, true)) {
                    for (boolean active : List.of(false, true))
                        admission(reverse, bounded, weighted, active);
                }
            }
            compiled(reverse);
        }
        interrupted();
        System.out.println("Matching, Boolean admission, shared reduced metadata and incremental light views passed");
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 1_000_000, 0, 16L << 20, () -> false, System::nanoTime);
    }

    private static void admission(boolean reverse, boolean bounded, boolean weighted, boolean active) {
        BigInteger shift = ONE.shiftLeft(127);
        BigInteger[] low = {ZERO, shift, TWO, ONE.negate()}, high = {bounded ? ONE : null, shift.add(ONE), TWO, ZERO};
        var rows = new ArrayList<Constraint>();
        // The fixed coordinate has a large coefficient. Only a live
        // non-unit coefficient on a free column admits the matching search.
        var coefficient = weighted ? TWO.negate() : ONE.negate();
        var maximum = shift.multiply(coefficient).add(shift.multiply(TWO));
        rows.add(new Constraint(Map.of(1, coefficient, 2, shift, 3, ONE), active ? maximum.subtract(ONE) : maximum));
        rows.add(new Constraint(Map.of(0, ONE, 1, ONE.negate()), ZERO));
        if (reverse) Collections.reverse(rows);
        var direct = budget();
        var paused = budget();
        var scan = new CountShapeScan(rows, low, high, true);
        try (var views = CountModelViews.create(rows, low, high, direct)) {
            long expected = direct.searchTicks();
            int yields = CountFrontierChecks.finish(paused, 1, () -> scan.step(paused, true));
            if (yields == 0 || paused.searchTicks() != expected || !scan.result().equals(views.original().shape()))
                throw new AssertionError("rescanned or lost a column");
            if (scan.matching() != (bounded && active && weighted) ||
                    scan.matching() != CountMeetInMiddle.supports(rows, low, high, direct))
                throw new AssertionError("wrong weighted row admission");
            if (scan.preferredBoolean() != (bounded && !weighted) ||
                    scan.preferredBoolean() != CountBoolean.preferred(rows, low, high, direct))
                throw new AssertionError("wrong shifted Boolean admission");
        }
        if (direct.reservedBytes() != 0 || paused.reservedBytes() != 0) throw new AssertionError("scan leak");
    }

    private static void compiled(boolean reverse) {
        int n = 19;
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, TWO);
        var unit = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) unit.put(i, ONE);
        var rows = new ArrayList<Constraint>();
        rows.add(new Constraint(unit, TWO));
        rows.add(new Constraint(unit, valueOf(3)));
        if (reverse) Collections.reverse(rows);
        var b = budget();
        try (var reduced = new CountReduction(rows, low, high, b);
             var m = CountModelViews.create(rows, low, high, b)) {
            while (!reduced.step()) {}
            var scan = reduced.scanShape(true);
            CountFrontierChecks.finish(b, 1, () -> scan.step(b, true));
            if (CountFrontierChecks.visit(b, 1, m::advanceLight) || m.compiledAlternatives())
                throw new AssertionError("published partial views");
            CountFrontierChecks.finish(b, 1, m::advanceLight);
            if (!m.compiledAlternatives() || m.available().stream().noneMatch(v -> v.name().equals("normalized")))
                throw new AssertionError("lost normalized rows");
            long before = b.searchTicks();
            if (!m.advanceLight() || !scan.step(b, true) || b.searchTicks() != before)
                throw new AssertionError("reopened a completed scan");
            m.addReduced(reduced);
            if (m.reduced().shape() != scan.result()) throw new AssertionError("recomputed the reduced shape");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("compiled views leaked");
    }

    private static void interrupted() {
        var b = budget();
        var row = new Constraint(Map.of(0, ONE, 1, ONE), ONE);
        try (var m = CountModelViews.create(List.of(row, row), new BigInteger[]{ZERO, ZERO}, new BigInteger[]{ONE, ONE}, b)) {
            if (CountFrontierChecks.visit(b, 1, m::advanceLight)) throw new AssertionError("missed pause");
            b.cancel();
            try { m.advanceLight(); throw new AssertionError("ignored cancellation"); }
            catch (CancellationException expected) {}
        }
        if (b.reservedBytes() != 0) throw new AssertionError("partial compilation leaked");
    }
}
