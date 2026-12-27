// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CancellationException;
import static java.math.BigInteger.*;

/** A rejected domain cannot justify reclaiming a paused matrix. */
public final class CountStructureAdmissionPressureTest {
    private static final List<ExactLinearProgram.Constraint> ROWS =
            Collections.nCopies(384, new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE));

    private static void decline(boolean packing, BigInteger[] lo, BigInteger[] hi, PlanningBudget budget) {
        if (packing) {
            try (var search = new CountBinPackingSearch(ROWS, lo, hi, budget, 100_000)) {
                if (!search.step() || search.counts() != null || search.infeasible()) throw new AssertionError("packing");
            }
        } else {
            try (var search = new CountCardinalitySearch(ROWS, lo, hi, budget, 100_000)) {
                if (!search.step() || search.counts() != null || search.infeasible()) throw new AssertionError("cardinality");
            }
        }
    }

    private static void pressure(boolean packing, int column, BigInteger high) {
        BigInteger[] lo = new BigInteger[128], hi = new BigInteger[128];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        hi[column] = high;
        long bytes = 1L << 20;
        long[] retained = { bytes - 8192L };
        var b = new PlanningBudget(0, 200_000, bytes, () -> false, System::nanoTime);
        if (!b.tryReserve(retained[0])) throw new AssertionError();
        var previous = b.parked(shortage -> {
            b.release(retained[0]);
            retained[0] = 0;
            return true;
        });
        try {
            decline(packing, lo, hi, b);
            if (retained[0] == 0 || b.reservedBytes() != retained[0]) throw new AssertionError("parked work evicted");
        } finally {
            b.parked(previous);
            b.release(retained[0]);
            if (b.reservedBytes() != 0) throw new AssertionError("leak");
        }
    }

    private static void interruption(boolean packing) {
        BigInteger[] lo = new BigInteger[8], hi = new BigInteger[8];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var small = new PlanningBudget(0, 200_000, 4096L, () -> false, System::nanoTime);
        decline(packing, lo, hi, small);
        if (small.reservedBytes() != 0) throw new AssertionError("refusal leak");
        PlanningBudget[] account = new PlanningBudget[1];
        account[0] = new PlanningBudget(0, 200_000, 1L << 20,
                () -> account[0] != null && account[0].reservedBytes() != 0, System::nanoTime);
        try {
            decline(packing, lo, hi, account[0]);
            throw new AssertionError("cancellation lost");
        } catch (CancellationException expected) {
            if (account[0].reservedBytes() != 0) throw new AssertionError("cancel leak");
        }
    }

    private static void shifted() {
        var budget = new PlanningBudget(0, 200_000, 1L << 20, () -> false, System::nanoTime);
        var lo = new BigInteger[]{valueOf(5), valueOf(3)};
        var hi = new BigInteger[]{valueOf(6), valueOf(3)};
        decline(true, lo, hi, budget);
        var row = new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), valueOf(-6));
        try (var search = new CountCardinalitySearch(List.of(row), lo, hi, budget, 200_000)) {
            while (!search.step()) {}
            if (!Arrays.equals(search.counts(), hi) || search.infeasible()) throw new AssertionError("shifted unit interval");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("witness leak");
    }

    public static void main(String[] args) {
        for (boolean packing : new boolean[]{false, true}) {
            for (int column : new int[]{0, 127}) {
                pressure(packing, column, valueOf(7));
                pressure(packing, column, null);
                pressure(packing, column, ONE.negate());
            }
            interruption(packing);
        }
        shifted();
    }
}
