// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.lang.reflect.*;

/** Observe a real CDCL closure before the portfolio resumes other work. */
public final class CountCoreClosureTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE;

    private static Field field(Object owner, String name) throws Exception {
        var f = owner.getClass().getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"partial", "late", "root", "second",
                "rootold", "partialold", "secondold", "lateold", "memory", "handoff", "handoffold", "proximity", "proximityold"} : args) run(mode);
    }

    private static void run(String arg) throws Exception {
        String mode = arg.replace("old", "");
        boolean partial = mode.equals("partial"), late = mode.equals("late"), refused = mode.equals("memory");
        boolean proximity = mode.equals("proximity");
        boolean handoff = mode.equals("handoff") || proximity;
        late |= handoff;
        int n = partial ? 20 : late || mode.equals("second") ? 12 : 4;
        int w = n - 1;
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < 3; i++) {
            for (var sign : List.of(O, O.negate())) {
                rows.add(new ExactLinearProgram.Constraint(Map.of(i, sign, (i + 1) % 3, sign,
                        w, late || partial ? sign : sign.shiftLeft(1)), sign));
            }
        }
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, O, 1, BigInteger.TWO), BigInteger.TWO));
        var low = new BigInteger[n];
        var high = new BigInteger[n];
        Arrays.fill(low, Z);
        Arrays.fill(high, O);
        // Expire immediately after the child's own final success. Neither
        // the owner nor the child is given a solution or an altered model.
        PlanningBudget[] account = new PlanningBudget[1];
        String marker = proximity ? "verified_witness" : "verified_candidate";
        var b = new PlanningBudget(handoff ? 1 : 0, 4_000_000, 1_000_000, 0, 64L << 20, () -> false,
                () -> handoff && account[0] != null && account[0].diagnostics().contains(marker)
                        ? 2_000_001L : 1L, !arg.endsWith("old"));
        account[0] = b;
        CountReduction identity;
        long held = b.availableBytes();
        b.reserve(held);
        try { identity = new CountReduction(rows, low, high, b); }
        finally { b.release(held); }
        try (identity) {
            if (!identity.step() || identity.variables() != n) throw new AssertionError("expected identity");
            try (var lp = CountLpSearch.create(identity, n, b)) {
                if (lp == null) throw new AssertionError("LP unavailable");
                var canonical = (CountCanonicalModel) field(lp, "canonical").get(lp);
                if (!canonical.projectedFrom(identity)) throw new AssertionError("coordinate mismatch");
                var order = canonical.order();
                var point = new double[n];
                int backup = -1;
                for (int i = 0; i < n; i++) {
                    if (order[i] < 3) point[i] = 0.5;
                    if (order[i] == w) backup = i;
                }
                var prices = new ExactLinearProgram.Constraint(Map.of(backup, O), Z);
                if (proximity) {
                    var neighbor = CountLpProximity.create(canonical.rows(), canonical.lower(), canonical.upper(),
                            point, prices, b);
                    if (neighbor == null) throw new AssertionError("neighborhood unavailable");
                    field(lp, "proximity").set(lp, neighbor);
                    field(lp, "proximityTried").setBoolean(lp, true);
                    while (!lp.step() && !neighbor.complete()) {}
                    if (lp.infeasible() || !b.diagnostics().contains(marker)) throw new AssertionError(b.diagnostics());
                    checkLate(lp.counts(), w);
                    checkLate(lp.counts(), w);
                    if (b.reservedBytes() == 0) throw new AssertionError("owner disposed too early");
                    return;
                }
                var core = CountLpCoreSearch.create(canonical.rows(), canonical.lower(), canonical.upper(),
                        point, prices, b);
                if (core == null) throw new AssertionError("core unavailable");
                // Fast-forward only dispatch. Neither the core nor its owner is given a result.
                field(lp, "core").set(lp, core);
                field(lp, "coreAfter").setLong(lp, 0);
                field(lp, "proximityTried").setBoolean(lp, true);
                var child = field(core, "search");
                var release = field(core, "released");
                int proven = 0;
                boolean done = false;
                held = refused ? b.availableBytes() : 0;
                if (held > 0) b.reserve(held);
                try {
                    for (int step = 0; step < 10000 && !core.complete() && !done; step++) {
                        var solver = (CountCdcl) child.get(core);
                        int before = release.getInt(core);
                        done = lp.step();
                        if (solver != null && solver.infeasible() && !solver.paused()) proven = before;
                    }
                } finally { b.release(held); }
                boolean closed = lp.infeasible();
                var counts = lp.counts();
                if (!core.complete()) throw new AssertionError("did not reach core handoff");
                if (!refused && !late && proven != Math.min(16, n - 3))
                    throw new AssertionError("missing expected CDCL proof");
                if (partial || refused) {
                    if (closed || counts != null) throw new AssertionError("restricted core was promoted");
                } else if (late) {
                    if (!done || closed || handoff && !b.diagnostics().contains(marker))
                        throw new AssertionError("missed alternative after local contradiction");
                    checkLate(counts, w);
                    checkLate(lp.counts(), w);
                } else if (!closed || !done || counts != null) {
                    throw new AssertionError("complete Boolean core proof discarded");
                }
            }
        } finally {
            if (b.reservedBytes() != 0) throw new AssertionError("resource leak");
        }
    }

    private static void checkLate(BigInteger[] counts, int w) {
        if (counts == null || !O.equals(counts[w]) || !Z.equals(counts[0])
                || !Z.equals(counts[1]) || !Z.equals(counts[2]))
            throw new AssertionError("missed alternative after local contradiction");
    }
}
