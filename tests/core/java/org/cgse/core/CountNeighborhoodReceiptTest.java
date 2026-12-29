// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** No reflection. RINS fixes the integral columns first. Only the last neighborhood can improve. */
public final class CountNeighborhoodReceiptTest {
    static long run(int extras, long cap, boolean enough) {
        int n = extras+4, z=n-1;
        BigInteger[] low = new BigInteger[n], high = new BigInteger[n], incumbent = new BigInteger[n], cost = new BigInteger[n];
        ExactRational[] point = new ExactRational[n];
        Arrays.fill(low, ZERO); Arrays.fill(high, ONE); Arrays.fill(incumbent, ZERO); Arrays.fill(cost, ONE);
        Arrays.fill(point, ExactRational.ZERO);
        for(int i=extras;i<z;i++){
            cost[i]=valueOf(3);
            point[i]=new ExactRational(ONE,TWO);
            if (i!=extras) incumbent[i]=ONE;
        }
        cost[z]=valueOf(4); point[z]=ExactRational.ONE; incumbent[z]=ONE;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        // Pair inequalities p+q+z>=2. z=1 needs at least two ones (cost 10);
        // z=0 needs all three (cost 9). LP optimum z=1,p=q=r=1/2 costs 17/2.
        for(int i=extras;i<z;i++) for(int j=i+1;j<z;j++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i,ONE.negate(),j,ONE.negate(),z,ONE.negate()),TWO.negate()));
        // Busy integral columns consume all eight release positions before z.
        for(int i=0;i<extras;i++) for(int j=i+1;j<extras;j++) for(int k=j+1;k<extras;k++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i,ONE,j,ONE,k,ONE),ONE));
        var budget = new PlanningBudget(0, cap, 2_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var arm = new CountNeighborhood(rows, low, high, point, budget).incumbent(incumbent, cost)) {
            try {
                while (!arm.step()) {}
                if (!enough) throw new AssertionError("unpaid improvement");
                var counts = arm.counts();
                if (counts == null || counts.length != n) throw new AssertionError("lost improving witness");
                // Strict improvement is unique. No supplementary material or cost rounding.
                for (int i = 0; i < n; i++) if (!counts[i].equals(i >= extras && i < z ? ONE : ZERO))
                    throw new AssertionError("incorrect counts " + Arrays.toString(counts));
            } catch (PlanningBudget.Exhausted stop) {
                if (enough || stop.limit() != PlanningBudget.Limit.SEARCH_LIMIT || arm.counts() != null) throw stop;
            }
            return budget.searchWork();
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
    }

    // Fix exactly one source at a time. Earlier zero-valued sources can
    // be individually infeasible, or valid but rejected after scheduling.
    private static void alternatives(int n, int blocked) {
        var lower = new BigInteger[n];
        var upper = new BigInteger[n];
        var point = new ExactRational[n];
        Arrays.fill(lower, ZERO);
        Arrays.fill(upper, ONE);
        Arrays.fill(point, ExactRational.ZERO);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var capacity = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            if (i < blocked) rows.add(new ExactLinearProgram.Constraint(Map.of(i, ONE), ZERO));
            capacity.put(i, ONE);
        }
        rows.add(new ExactLinearProgram.Constraint(capacity, ONE));
        var region = new BitSet(n);
        region.set(0, n);
        var budget = new PlanningBudget(0, 1_000_000, 16L << 20, () -> false, System::nanoTime);
        var seen = new BitSet(n);
        try (var arm = new CountNeighborhood(rows, lower, upper, point, budget).failureRegion(region)) {
            while (true) {
                while (!arm.step()) {}
                var counts = arm.counts();
                if (counts == null) break;
                int changed = -1;
                for (int i = 0; i < n; i++) {
                    if (counts[i].signum() == 0) continue;
                    if (i < blocked || changed >= 0 || !ONE.equals(counts[i]))
                        throw new AssertionError("Invalid repair " + Arrays.toString(counts));
                    changed = i;
                }
                if (changed < 0 || seen.get(changed)) throw new AssertionError("Replayed a rejected repair");
                seen.set(changed);
                arm.rejectFailureCandidate();
            }
            if (seen.cardinality() != n - blocked) throw new AssertionError("Unvisited alternatives " + seen);
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("Failure neighborhood leaked");
        }
    }

    public static void main(String[] args) {
        alternatives(25, 0);
        alternatives(37, 34);
        for (int extras = 8; extras <= 13; extras++) {
            long paid = run(extras, 196_592, true);
            run(extras, paid, true);
            run(extras, paid - 1, false);
        }
    }
}
