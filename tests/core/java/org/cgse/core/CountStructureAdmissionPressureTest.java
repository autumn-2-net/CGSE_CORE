// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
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
            try (var search = new CountBinPackingSearch(ROWS, lo, hi, budget)) {
                if (!search.step() || search.counts() != null || search.infeasible()) throw new AssertionError("packing");
            }
        } else {
            try (var search = new CountCardinalitySearch(ROWS, lo, hi, budget)) {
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
            var offers = CountStructureSearch.choices(ROWS, lo, hi, b);
            if (offers.cardinality() != null || offers.packing() != null)
                throw new AssertionError("Unsupported width claimed service");
            if (offers.repair() != (high == null || high.signum() < 0 ? null : CountAlgorithm.RESIDUAL_FIT))
                throw new AssertionError("Invalid structural repair on width " + high);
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
        var offers = CountStructureSearch.choices(List.of(row), lo, hi, budget);
        if (offers.packing() != null) throw new AssertionError("Shifted bit treated as a bin");
        if (offers.repair() != CountAlgorithm.COVER_SEARCH) throw new AssertionError("Lost shifted cover");
        try (var search = offers.cardinality()) {
            if (search == null) throw new AssertionError("Lost shifted cardinality");
            while (!search.step()) {}
            if (!Arrays.equals(search.counts(), hi) || search.infeasible()) throw new AssertionError("shifted unit interval");
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("witness leak");
    }

    private static void widePacking() {
        // Twenty bins and 520 binary variables. Every item fits alone,
        // even the lightest pair cannot fit together. Thus the optimum is 20.
        int bins = 20, items = bins + 6, size = bins * items;
        var lo = new BigInteger[size];
        var hi = new BigInteger[size];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var goal = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < items; i++) {
            var group = new LinkedHashMap<Integer, BigInteger>();
            for (int j = 0; j < bins; j++) {
                group.put(i * bins + j, ONE);
                goal.put(i * bins + j, ONE.negate());
            }
            rows.add(new ExactLinearProgram.Constraint(group, ONE));
        }
        for (int j = 0; j < bins; j++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            for (int i = 0; i < items; i++) terms.put(i * bins + j, valueOf((1L << 27) + i));
            rows.add(new ExactLinearProgram.Constraint(terms, valueOf((1L << 27) + items)));
        }
        rows.add(new ExactLinearProgram.Constraint(goal, valueOf(-bins)));
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        var offers = CountStructureSearch.choices(rows, lo, hi, budget);
        if (offers.packing() == null || offers.cardinality() != null)
            throw new AssertionError("The single-word restriction leaked into packing");
        try (var search = new CountBinPackingSearch(rows, lo, hi, budget)) {
            if (search.step()) throw new AssertionError("Lost bin frontier");
            long held = budget.reservedBytes();
            search.trim(budget.availableBytes() + 1, PlanningBudget.Pressure.CACHE);
            if (budget.reservedBytes() >= held) throw new AssertionError("Unreclaimable dominance table");
            long spare = budget.availableBytes();
            if (!budget.tryReserve(spare)) throw new AssertionError("Pressure setup");
            try {
                while (!search.step()) {}
                var x = search.counts();
                if (x == null || search.infeasible()) throw new AssertionError("Lost stack under pressure");
                for (var row : rows) {
                    var sum = ZERO;
                    for (var term : row.terms().entrySet()) {
                        var v = x[term.getKey()];
                        if (!v.equals(ZERO) && !v.equals(ONE)) throw new AssertionError("Invalid choice");
                        sum = sum.add(term.getValue().multiply(v));
                    }
                    if (sum.compareTo(row.upper()) > 0) throw new AssertionError("Unfunded choice");
                }
            } finally {
                budget.release(spare);
            }
        }
        if (budget.reservedBytes() != 0) throw new AssertionError("Leaked bin stack");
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
        widePacking();
    }
}
