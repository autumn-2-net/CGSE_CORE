// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

import org.cgse.core.CountViewCursor.Engine;
import org.cgse.core.ExactLinearProgram.Constraint;

import static java.math.BigInteger.*;

/** An unrelated live proposal cannot remove the branch's domain search. */
public final class CountBranchViewAdmissionTest {
    public static void main(String[] args) {
        for (int n : new int[]{5, 7, 9}) {
            run(n, true, Engine.JUMP, true);
            run(n, true, Engine.JUMP, false);
            run(n, false, Engine.JUMP, true);
            run(n, true, Engine.PB, true);
        }
    }

    private static void run(int n, boolean impossible, Engine view, boolean branch) {
        // An odd cycle admits floor(n/2) disjoint choices at alternating
        // positions. Adding its edge rows proves that one more is impossible.
        var rows = new ArrayList<Constraint>();
        var demand = new LinkedHashMap<Integer, BigInteger>();
        for (int i = 0; i < n; i++) {
            demand.put(i, ONE.negate());
            rows.add(new Constraint(Map.of(i, ONE, (i + 1) % n, ONE), ONE));
        }
        rows.add(new Constraint(demand, valueOf(-(n / 2 + (impossible ? 1 : 0)))));
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, ZERO);
        Arrays.fill(high, ONE);

        var off = new HashSet<>(Set.of("count_suffix", "count_reachability", "count_row_balance",
                "count_zero_half", "count_probing", "count_neighborhood", "count_congruence"));
        for (var algorithm : CountAlgorithm.values())
            if (algorithm != CountAlgorithm.VIEWS && !(branch && algorithm == CountAlgorithm.DOMAINS))
                off.add(algorithm.id);
        for (var engine : Engine.values()) if (engine != view) off.add(engine.id);
        for (var role : CountBranchRole.values()) if (!role.primary()) off.add(role.id);
        var b = new PlanningBudget(0, 100_000, 100_000, 0, 16L << 20, () -> false, System::nanoTime)
                .disableAlgorithms(off);
        b.enableAlgorithmMetrics();
        var result = CountModelReplay.solve("main-counts", rows, low, high, b, 100_000);
        if (b.reservedBytes() != 0) throw new AssertionError("Retained domain workspace");
        var services = b.algorithmMetrics().algorithms();
        if (!services.containsKey(view.id)) throw new AssertionError("Missing view " + view);
        if (impossible) {
            if (result.counts() != null || result.infeasible() != branch ||
                    services.containsKey(CountAlgorithm.DOMAINS.id) != (branch && view != Engine.PB))
                throw new AssertionError("Lost or duplicated proof search " + n + " " + services.keySet());
        } else {
            var x = result.counts();
            if (result.infeasible() || x == null || !Arrays.stream(x).reduce(ZERO, BigInteger::add).equals(valueOf(n / 2)))
                throw new AssertionError("Missing alternating solution");
            for (int i = 0; i < n; i++)
                if (x[i].signum() < 0 || x[i].add(x[(i + 1) % n]).compareTo(ONE) > 0)
                    throw new AssertionError("Overlapping choices");
        }
    }
}
