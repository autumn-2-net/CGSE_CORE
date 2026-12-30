// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
// Maintained from RepairBudgetProbe-e4081904e5e0. The original is archived in probes/java.
package org.cgse.core;

public final class RepairBudgetProbe {
    public static void main(String[] args) {
        int found = 0;
        for (long quota : new long[]{250000, 500000, 1000000, 2000000, 4000000}) {
            for (int order = 0; order < 3; order++) {
                var model = RepairSchedulingProbe.coloring(4, order);
                boolean sat = RepairSchedulingProbe.run(model, quota, 64L << 20, 0);
                if (sat) found++;
                System.out.println("quota=" + quota + " order=" + order + " found=" + sat);
            }
        }
        if (found == 0) throw new AssertionError("No verified clique repairs");
    }
}
