// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;

/** Two exact one-dimensional arithmetic decisions cover the two values of x. */
public final class CountInterfaceClosureTest {
    private static final BigInteger Z = BigInteger.ZERO, O = BigInteger.ONE, H = BigInteger.valueOf(80);

    private static void pair(List<ExactLinearProgram.Constraint> rows, int id, int rhs) {
        for (long sign : new long[]{1, -1}) {
            Map<Integer, BigInteger> terms = new LinkedHashMap<>();
            terms.put(0, BigInteger.valueOf(-sign));
            terms.put(id, BigInteger.valueOf(2 * sign));
            rows.add(new ExactLinearProgram.Constraint(terms, BigInteger.valueOf(rhs * sign)));
        }
    }

    public static void main(String[] args) {
        for (String mode : args.length == 0 ? new String[]{"last", "first", "open", "memory", "single",
                "closed", "reverse", "retained", "plain", "cut", "closedold", "cutold"} : args) run(mode);
    }

    private static void run(String arg) {
        boolean next = !arg.endsWith("old");
        String mode = arg.replace("old", "");
        boolean sat = mode.equals("last") || mode.equals("first") || mode.equals("open") || mode.equals("memory");
        boolean skipped = mode.equals("single") || mode.equals("memory");
        boolean stop = mode.equals("open") || mode.equals("cut");
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        int a = (sat && !mode.equals("first")) || mode.equals("reverse") ? 101 : 100;
        int d = mode.equals("reverse") || mode.equals("first") ? 100 : 101;
        pair(rows, 1, a);
        pair(rows, 2, d);
        var low = new BigInteger[]{Z, Z, Z};
        var high = new BigInteger[]{mode.equals("single") ? H : O, H, H};
        var b = new PlanningBudget(0, 4_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, next);
        if (!mode.equals("plain")) b.proofJournal(new CountProof.Journal(8L << 20));
        boolean done = false, stopped = false, closed;
        BigInteger[] counts;
        int certificates = 0;
        try (var s = new CountSeparator(rows, low, high, b, 200_000)) {
            if (mode.equals("retained")) s.retained();
            long held = 0;
            try {
                for (int step = 1; step <= 10000; step++) {
                    done = s.step();
                    if (step == 1 && mode.equals("memory")) {
                        held = b.availableBytes();
                        b.reserve(held);
                    }
                    if (b.proofJournal() != null) {
                        int before = certificates;
                        certificates = 0;
                        for (var proof : b.proofJournal().entries()) {
                            if (proof.closed() && proof.variables() == 1) {
                                if (CountProof.verify(proof, 1_000_000) != CountProof.Verdict.VERIFIED)
                                    throw new AssertionError("invalid local proof " + proof);
                                certificates++;
                            }
                        }
                        if (before < certificates) System.out.println(arg + " local=" + certificates +
                                " step=" + step + " work=" + b.nodes() + " done=" + done + " closed=" + s.infeasible());
                        if (stop && certificates == (sat ? 1 : 2) && !done && !stopped) {
                            b.charge(b.remainingWork());
                            stopped = true;
                        }
                    }
                    if (done) break;
                }
            } catch (PlanningBudget.Exhausted failure) {
                if (!stopped) throw failure;
            } finally {
                b.release(held);
            }
            closed = s.infeasible();
            counts = s.counts();
        }
        if (b.reservedBytes() != 0) throw new AssertionError("resource leak");
        if (stop && certificates != (sat ? 1 : 2)) throw new AssertionError("cut missed local certificate");
        if (sat || skipped) {
            if (closed) throw new AssertionError("partial rejection escaped its tuple");
            if ((skipped || stop) && counts != null) throw new AssertionError("unexpected witness");
            if (!skipped && !stop && !Arrays.equals(counts, new BigInteger[]{
                    BigInteger.valueOf(a % 2), BigInteger.valueOf((a + 1) / 2), BigInteger.valueOf((d + 1) / 2)}))
                throw new AssertionError("wrong feasible tuple");
        } else {
            if (!mode.equals("plain") && certificates != 2) throw new AssertionError("missing two local proofs");
            if (!done || !closed || counts != null) throw new AssertionError("lost complete parity proof, mode=" + arg);
        }
    }
}
