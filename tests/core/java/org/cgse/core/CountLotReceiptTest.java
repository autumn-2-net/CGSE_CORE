// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0
package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Three mutually coupled processing lots. Stop exactly as the last original material row is checked. */
public final class CountLotReceiptTest {
    public static void main(String[] args) {
        for (String mode : args.length == 0 ? "control paid partial reversecontrol reverse reversepartial".split(" ") : args) sample(mode);
        System.out.println("CountLotReceiptTest PASS");
    }

    private static void sample(String mode) {
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        for (int i = 0; i < 3; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.ONE), BigInteger.valueOf(100)));
        for (int i = 0; i < 3; i++) for (int sign : new int[]{1, -1})
            rows.add(new ExactLinearProgram.Constraint(Map.of(i, BigInteger.valueOf(17 * sign),
                    (i + 1) % 3, BigInteger.valueOf(-3 * sign), (i + 2) % 3, BigInteger.valueOf(5 * sign)),
                    BigInteger.valueOf(190 * sign + 1)));
        if (mode.contains("reverse")) Collections.reverse(rows);
        long end = run(rows, 1_000_000, false);
        if (!mode.contains("control"))
            run(rows, end - (mode.contains("partial") ? 1 : 0), mode.contains("partial"));
    }

    private static long run(List<ExactLinearProgram.Constraint> rows, long limit, boolean partial) {
        var budget = new PlanningBudget(0, limit, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
        try (var bounds = new CountBounds(3, rows, budget, rows.size())) {
            bounds.enableCandidates();
            long prior = -1;
            boolean done = false;
            try {
                while (!done) {
                    prior = budget.searchWork();
                    done = bounds.step();
                }
            } catch (PlanningBudget.Exhausted exhausted) {
                if (!partial) throw new AssertionError("all input and output rows paid, count vector lost", exhausted);
            }
            boolean accepted = budget.diagnostics().contains("count_parameter_witness");
            long used = budget.searchWork();
            System.out.println("limit=" + limit + " lastCost=" + (used - prior) + " spent=" + used +
                    " verified=" + accepted + " proposal=" + (bounds.proposal() != null));
            if (bounds.blocked() || partial && accepted) throw new AssertionError("invalid proof");
            // (10,10,10) fits. At the largest absolute deviation d, the row error is >= (17-3-5)d > 1.
            if (!partial && (!accepted || bounds.proposal() == null ||
                    !Arrays.equals(bounds.proposal().counts(), new BigInteger[]{BigInteger.TEN, BigInteger.TEN, BigInteger.TEN})))
                throw new AssertionError("missing exact lots " + budget.diagnostics());
            // Every real row costs a step plus at least one nonzero coefficient. Ignore an empty terminal poll.
            return used - prior == 1 ? prior : used;
        } finally {
            if (budget.reservedBytes() != 0) throw new AssertionError("leak " + budget.reservedBytes());
        }
    }
}
