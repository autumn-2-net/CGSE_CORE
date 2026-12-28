// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Charging a control hop must not change the child's integer search budget. */
public final class CountInterfaceServiceTest {
    public static void main(String[] args) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 1; i <= 2; i++) {
            var terms = new LinkedHashMap<Integer, BigInteger>();
            terms.put(0, BigInteger.ONE.negate());
            terms.put(i, BigInteger.TWO);
            rows.addAll(CountEqualitySupportTest.pair(terms, BigInteger.valueOf(101)));
        }
        BigInteger z = BigInteger.ZERO, h = BigInteger.valueOf(80);
        BigInteger[] low = {z, z, z}, high = {BigInteger.ONE, h, h};
        var outer = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
        var direct = new PlanningBudget(0, 4_000_000, 64L << 20, () -> false, System::nanoTime);
        long cap = 200_000;
        try (var separator = new CountSeparator(rows, low, high, outer, cap)) {
            check(!separator.step(), "Failed to prepare wide search");
            long setup = separator.work();
            direct.charge(setup);
            try (var local = new CountInterfaceSearch(rows, low, high, direct, cap - setup)) {
                long mark = outer.serviceTicks(), other = direct.serviceTicks();
                long nested = direct.threadSearchTicks();
                int visits = 0;
                while (true) {
                    visits++;
                    boolean done = separator.step();
                    check(done == local.step(), "Delegation changed the search horizon");
                    check(outer.searchWork() == direct.searchWork(), "Separator counted the interface visit as a second search operation");
                    if (done) break;
                }
                long localTime = direct.serviceTicks() - other;
                check(localTime > direct.threadSearchTicks() - nested, "Conditional delegation missing from service");
                check(outer.serviceTicks() - mark == localTime + visits * (long) PlanningBudget.WORK_SCALE,
                        "A separator callback should consume one service step");
                BigInteger[] point = {BigInteger.ONE, BigInteger.valueOf(51), BigInteger.valueOf(51)};
                check(Arrays.equals(point, local.counts()) && Arrays.equals(point, separator.counts()), "Lost the unique integer assignment");
            }
        }
        check(outer.reservedBytes() == 0 && direct.reservedBytes() == 0, "Forwarding leaked memory");
        System.out.println("Scoped cutset delegation preserves search and consumes service");
    }

    private static void check(boolean ok, String reason) { if (!ok) throw new AssertionError(reason); }
}