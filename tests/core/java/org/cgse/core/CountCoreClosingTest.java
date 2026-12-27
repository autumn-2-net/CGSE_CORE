// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.lang.reflect.Field;
import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** An independently replayed empty soft core proves just its current hard system. */
public final class CountCoreClosingTest {
    private static Field field(Class<?> c, String name) throws Exception {
        var f = c.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"hard", "direct", "soft"} : args)
            run(mode);
    }

    private static void run(String mode) throws Exception {
        boolean softOnly = mode.equals("soft");
        var positive = new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate());
        var tautology = new ExactLinearProgram.Constraint(Map.of(0, ONE), ONE);
        var hard = List.of(softOnly ? tautology : positive);
        var preferences = new ArrayList<CountSoftSearch.Soft>();
        for (int i = 0; i < 8; i++)
            preferences.add(new CountSoftSearch.Soft(softOnly && i == 0 ? positive : tautology, ONE));
        var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        var zero = new BigInteger[]{ZERO};
        var minimizer = field(CountCoreSoft.class, "minimizer");
        if (mode.equals("direct")) {
            try (var owner = new CountCoreSoft(hard, zero, zero, List.of(), b, 16384)) {
                while (!owner.step() && minimizer.get(owner) == null) {}
                System.out.println(mode + " proof=" + owner.infeasible() + " work=" + b.nodes());
                if (!owner.infeasible()) {
                    var m = (CountCoreMinimize) minimizer.get(owner);
                    if (m == null || !m.core().isEmpty() ||
                            CountProof.verify(m.certificate(), 65536) != CountProof.Verdict.VERIFIED)
                        throw new AssertionError("No hard-only certificate");
                    throw new AssertionError("Verified hard-only proof unnecessarily deferred");
                }
            }
        } else {
            var child = field(CountSoftSearch.class, "cores");
            try (var owner = new CountSoftSearch(hard, zero, zero, preferences, b, 32768)) {
                boolean saw = false;
                while (true) {
                    var core = (CountCoreSoft) child.get(owner);
                    var m = core == null ? null : (CountCoreMinimize) minimizer.get(core);
                    boolean done = owner.step();
                    if (m != null && m.core().isEmpty()) {
                        var proof = m.certificate();
                        if (!proof.closed() || CountProof.verify(proof, 65536) != CountProof.Verdict.VERIFIED)
                            throw new AssertionError("No checked hard-only replay");
                        saw = true;
                        System.out.println(mode + " scope=" + proof.scope() + " child=" + core.infeasible() +
                                " owner=" + owner.infeasible() + " work=" + b.nodes());
                        b.charge(b.remainingWork());
                        if (!done || !owner.infeasible() || !core.infeasible() || softOnly)
                            throw new AssertionError("Lost or overpromoted empty-core closure");
                        break;
                    }
                    if (done) break;
                }
                if (softOnly) {
                    if (owner.infeasible() || owner.counts() == null || !ONE.equals(owner.cost()))
                        throw new AssertionError("Soft conflict closed a satisfiable hard model " + b.diagnostics());
                } else if (!saw) throw new AssertionError("No minimizer handoff " + b.diagnostics());
            }
        }
        if (b.reservedBytes() != 0) throw new AssertionError("Leaked " + b.reservedBytes());
    }
}
