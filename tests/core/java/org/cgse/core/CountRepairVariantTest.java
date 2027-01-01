// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;
import static org.cgse.core.CountLatticeStructure.Face;
import static org.cgse.core.ExactLinearProgram.Constraint;

/** Distinct LP starts may induce the same integer edits, even for signed bands. */
public final class CountRepairVariantTest {
    private final BigInteger[] low = new BigInteger[10], high = new BigInteger[10];
    private final ExactRational[] point = new ExactRational[10], other;
    private final List<Constraint> rows = new ArrayList<>();

    private CountRepairVariantTest(boolean reverse) {
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);
        Arrays.fill(point, new ExactRational(ONE, valueOf(3)));
        point[0] = point[1] = new ExactRational(ONE, TWO);
        point[2] = ExactRational.ZERO;
        other = point.clone();
        other[9] = new ExactRational(TWO, valueOf(3));

        // x=y, 1 <= x+y+z <= 2 and 2z <= 1 force x=y=1, z=0.
        // Reverse only the band to interchange its two orientations.
        add(0, 0, 1, 1, -1);
        add(0, 0, -1, 1, 1);
        add(2, 0, 1, 1, 1, 2, 1);
        add(-1, 0, -1, 1, -1, 2, -1);
        if (reverse) Collections.swap(rows, 2, 3);
        add(1, 2, 2);
        for (int i = 3; i < point.length; i++) add(1, 2, 1, i, 1);
    }

    private void add(int rhs, int... terms) {
        Map<Integer, BigInteger> row = new LinkedHashMap<>();
        for (int i = 0; i < terms.length; i += 2) row.put(terms[i], valueOf(terms[i + 1]));
        rows.add(new Constraint(row, valueOf(rhs)));
    }

    private static PlanningBudget budget() {
        return new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
    }

    private long measure(ExactRational[] alternative, boolean feasible) {
        var b = budget();
        var queue = new AnytimeQueue(b);
        var repair = queue.add("repair");
        queue.add("peer");
        long peer = 0, largest = 0;
        try (var search = new CountRepairPortfolio(rows, low, high, point, alternative, b)) {
            boolean done = false;
            while (!done) {
                var ticket = queue.select();
                try (var turn = ticket.begin()) {
                    if (ticket == repair) {
                        long before = b.searchWork();
                        done = search.step();
                        largest = Math.max(largest, b.searchWork() - before);
                    } else {
                        b.charge(1);
                        peer++;
                    }
                }
            }
            var result = search.counts();
            if ((result != null) != feasible) throw new AssertionError("lost the only feasible band or returned a false witness");
            if (result != null) {
                for (int i = 0; i < result.length; i++) {
                    boolean domain = result[i].equals(ZERO) || result[i].equals(ONE);
                    if (!domain || i < 2 && !result[i].equals(ONE) || i == 2 && !result[i].equals(ZERO))
                        throw new AssertionError("invalid integer counts " + Arrays.toString(result));
                }
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked repair workspace");
        long work = b.searchWork() - peer;
        // Diving and lattice repair can each earn one share plus one
        // indivisible visit. Adding orientations cannot earn more.
        if (work > 2 * (peer + largest)) throw new AssertionError("inflated service " + work + " vs " + peer);
        return work;
    }

    private void test() {
        measure(other, true);
        add(1, 0, 2); // x <= 1/2 blocks every integer point, forcing a full attempt.
        long single = measure(null, false), duplicate = measure(other, false);
        var b = budget();
        try (var table = CountLatticeStructure.create(rows, b);
             var first = new CountLatticeRepair(rows, low, high, point, Face.RELAXATION, b, table)) {
            // Duplicate detection should cost less than preparing another cold index.
            if (duplicate > single + b.searchWork()) throw new AssertionError("repeated edits " + single + " -> " + duplicate);
            if (first.step() || !first.coversStart(other, Face.RELAXATION))
                throw new AssertionError("equivalent start unavailable");
            var shifted = other.clone();
            shifted[9] = ExactRational.ONE;
            if (first.coversStart(shifted, Face.RELAXATION))
                throw new AssertionError("different edit origin merged");
            first.trim(b.availableBytes() + 1);
            if (first.coversStart(other, Face.RELAXATION)) throw new AssertionError("trimmed index suppressed fresh search");
        }
        if (b.reservedBytes() != 0) throw new AssertionError("leaked index");
    }

    public static void main(String[] args) {
        new CountRepairVariantTest(false).test();
        new CountRepairVariantTest(true).test();
    }
}
