// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

/** Fractional costs must not be rounded a second time on transfer
 * from an arm to the coordinator's clock. */
public final class PlanningGrantClockTest {
    public static void main(String[] args) {
        for (int local = 0; local < 8; local++) {
            for (int sibling = 0; sibling < 8; sibling++) {
                for (int compile = 0; compile < 8; compile++) {
                    var b = new PlanningBudget(0, 1000, () -> false);
                    var charges = new PlanningBudget.Charges();
                    long paid = charges.addTicks(b.operations(PlanningBudget.Operation.SCAN, 0, local));
                    b.operations(PlanningBudget.Operation.SCAN, 0, sibling);
                    for (int j = 0; j < compile; j++) b.compilationScan();
                    long grant = 5;
                    long expiry = charges.deadline(b, grant);
                    long expected = grant + paid + (sibling + compile) / 4;
                    if (expiry != expected) throw new AssertionError("deadline " + expiry + "/" + expected);
                    // The two clocks need not be at the same fractional offset.
                    // Check every prefix up to expiry, including uncharged visits.
                    long added = 0;
                    while (b.nodes() < expiry) {
                        added += charges.addTicks(b.operation(PlanningBudget.Operation.SCAN, 0));
                        if (expiry - b.nodes() > grant - added) throw new AssertionError("Fractional credit renewed");
                    }
                }
            }
        }
    }
}
