// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.lang.reflect.Field;
import java.util.*;

/** A finite exact search is still exact when resumed by CountViewSearch. */
public final class CountAdoptedProofTest {
    private static Field field(Object owner, String name) throws Exception {
        Field f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"closed", "witness", "domain"} : args)
            run(mode);
    }

    private static void run(String mode) throws Exception {
        boolean proof = !mode.equals("witness");
        boolean encoded = mode.equals("domain");
        // Disjoint chordless odd cycles. At most floor(width/2) vertices
        // per cycle. The even-index prefix attains that bound. Three copies
        // leave slack in the fractional relaxation, avoiding early saturation.
        int width = encoded ? 11 : proof ? 7 : 13;
        int cycles = proof ? 3 : 1;
        int n = width * cycles;
        int need = cycles * (width / 2) + (proof ? 1 : 0);
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        var sum = new LinkedHashMap<Integer, BigInteger>();
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        for (int i = 0; i < n; i++) {
            int next = i / width * width + (i + 1) % width;
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE, next, BigInteger.ONE), BigInteger.ONE));
            sum.put(i, BigInteger.ONE.negate());
            low[i] = BigInteger.ZERO;
            high[i] = BigInteger.ONE;
        }
        rows.add(new ExactLinearProgram.Constraint(sum, BigInteger.valueOf(-need)));
        var b = new PlanningBudget(0, 8_000_000, 8_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var reduction = new CountReduction(rows, low, high, b);
             var models = CountModelViews.create(rows, low, high, b);
             var views = new CountViewSearch(models, b)) {
            while (!reduction.step()) {}
            CountContinuation exact = encoded
                    ? new CountDomainSearch(reduction.rows(), reduction.lower(), reduction.upper(), b, 1024).retained()
                    : new CountDecisionDiagram(reduction.rows(), reduction.lower(), reduction.upper(), b, 2048).retained();
            try {
                while (!exact.step()) {}
                if (!exact.paused() || views.infeasible() || exact.counts() != null)
                    throw new AssertionError("Fixture must reach a genuine pause before finishing: " + b.diagnostics());
                if (!views.retain(reduction, exact)) throw new AssertionError("Adoption declined");
                var arm = ((List<?>) field(views, "searches").get(views)).get(0);
                var active = field(views, "active");
                var done = field(arm, "done");
                views.resume(262144);
                // Inject only the dispatch order. A different solver finishing
                // this tiny instance first would mask a dropped handoff.
                while (!done.getBoolean(arm)) {
                    if (active.get(views) == null) active.set(views, arm);
                    boolean handoff = views.step();
                    if (views.infeasible() && !done.getBoolean(arm))
                        throw new AssertionError("A mere handoff discharged the proof");
                    if (handoff && !done.getBoolean(arm)) views.resume(262144);
                }
                boolean closed = encoded ? ((CountDomainSearch) exact).infeasible() : ((CountDecisionDiagram) exact).infeasible();
                System.out.println(mode + " work=" + exact.work() + " specialist_proved=" + closed +
                        " portfolio_proved=" + views.infeasible() + " counts=" + Arrays.toString(views.counts()));
                if (closed != proof) throw new AssertionError("Fixture did not reach the expected specialist result");
                if (views.infeasible() != proof || (views.counts() == null) != proof)
                    throw new AssertionError("Complete specialist result lost on adoption");
                if (!proof) {
                    var x = views.counts();
                    if (x.length != n || Arrays.stream(x).anyMatch(v -> v.signum() < 0 || v.compareTo(BigInteger.ONE) > 0))
                        throw new AssertionError("Invalid count bounds");
                    for (var row : rows) {
                        BigInteger lhs = BigInteger.ZERO;
                        for (var e : row.terms().entrySet()) lhs = lhs.add(x[e.getKey()].multiply(e.getValue()));
                        if (lhs.compareTo(row.upper()) > 0) throw new AssertionError("Invalid restored counts");
                    }
                }
            } finally {
                exact.close();
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
    }
}
