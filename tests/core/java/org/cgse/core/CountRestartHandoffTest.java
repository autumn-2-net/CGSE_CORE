// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import static java.math.BigInteger.*;

/** An implication crossing a restart boundary must still reach exact verification. */
public final class CountRestartHandoffTest {
    public static void main(String[] args) {
        for (boolean cdcl : List.of(true, false)) {
            int groups = cdcl ? 32 : 64;
            for (boolean fixed : List.of(false, true)) {
                long used = solve(cdcl, groups, fixed, cdcl ? 2800 : 19000);
                if (used != solve(cdcl, groups, fixed, 65536) ||
                        used != solve(cdcl, groups, fixed, 1024)) throw new AssertionError("Restarted completed point");
                for (int side : List.of(groups - 1, groups + 1))
                    if (solve(cdcl, side, fixed, 65536) != solve(cdcl, side, fixed, 1024))
                        throw new AssertionError("Yield changed a neighboring search");
            }
        }
        System.out.println("Restart boundary: completed and neighboring assignments, fixed columns and continuations passed");
    }

    private static long solve(boolean cdcl, int groups, boolean fixed, int grant) {
        int n = 1 + 2 * groups + (fixed ? 1 : 0);
        var lo = new BigInteger[n];
        var hi = new BigInteger[n];
        Arrays.fill(lo, ZERO);
        Arrays.fill(hi, ONE);
        if (fixed) hi[n - 1] = ZERO;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int k = 0; k < groups; k++) {
            int x = 2 * k + 1, y = x + 1;
            // Either one shared supplier or the matched pair in every group.
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate(), x, ONE.negate(), y, ONE.negate()), ONE.negate()));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, ONE, y, ONE.negate()), ZERO));
            rows.add(new ExactLinearProgram.Constraint(Map.of(x, ONE.negate(), y, ONE), ZERO));
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE, x, ONE), ONE));
        }
        var b = new PlanningBudget(0, 1_000_000, 32L << 20, () -> false, System::nanoTime);
        b.start();
        BigInteger[] p;
        try {
            if (cdcl) try (var search = new CountCdcl(rows, lo, hi, b, grant).retained()) {
                while (true) {
                    if (!search.step()) continue;
                    if (!search.paused()) break;
                    if (grant != 1024) throw new AssertionError("CDCL discarded a complete assignment");
                    search.resume(grant);
                }
                if (search.infeasible()) throw new AssertionError("CDCL contradiction");
                p = search.counts();
            } else try (var search = new CountLcg(rows, lo, hi, b, grant)) {
                search.guide(new double[n]);
                while (true) {
                    if (!search.step()) continue;
                    if (!search.paused()) break;
                    if (grant != 1024) throw new AssertionError("LCG discarded a complete assignment");
                    search.resume(grant);
                }
                if (search.infeasible()) throw new AssertionError("LCG contradiction");
                p = search.counts();
            }
            if (p == null || p.length != n || !p[0].equals(ZERO) && !p[0].equals(ONE))
                throw new AssertionError("No integral route");
            for (int i = 1; i <= 2 * groups; i++)
                if (!p[i].equals(ONE.subtract(p[0]))) throw new AssertionError("Incomplete alternative");
            if (fixed && !p[n - 1].equals(ZERO)) throw new AssertionError("Fixed column");
            return b.searchWork();
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("Retained restart state");
        }
    }
}
