// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import static java.math.BigInteger.*;

/** A fully verified cut must be visible in the same charged operation. */
public final class CountFarkasClosingTest {
    public static void main(String[] args) throws Exception {
        for (String mode : args.length == 0 ? new String[]{"direct", "unused", "edge", "stocked"} : args)
            run(mode);
    }

    private static void run(String mode) throws Exception {
        // A goal needs one firing x, which costs two units of raw stock.
        // Integral floor proves x<=0. With two raw, x=1 is feasible.
        var rows = new ArrayList<ExactLinearProgram.Constraint>();
        boolean enough = mode.equals("stocked");
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE.negate()), ONE.negate()));
        rows.add(new ExactLinearProgram.Constraint(Map.of(0, TWO), enough ? TWO : ONE));
        int padding = mode.equals("edge") ? 58 : mode.equals("unused") ? 1 : 0;
        for (int i = 0; i < padding; i++)
            rows.add(new ExactLinearProgram.Constraint(Map.of(0, ONE), valueOf(i+3)));
        var cursor = CountFarkasProof.class.getDeclaredField("index");
        cursor.setAccessible(true);
        var phase = CountFarkasProof.class.getDeclaredField("phase");
        phase.setAccessible(true);
        int first = -1, published = -1;
        for (int grant = 0; grant <= 80 && published < 0; grant++) {
            var b = new PlanningBudget(0, 1_000_000, 1_000_000, 0, 64L << 20, () -> false, System::nanoTime, true);
            try (var proof = new CountFarkasProof(1, rows, b, 1_000_000)) {
                while (!phase.get(proof).toString().equals("VERIFY")) {
                    if (proof.step()) {
                        if (!enough || proof.blocked()) throw new AssertionError("No valid control or failed separator");
                        break;
                    }
                }
                b.charge(b.remainingWork() - grant);
                try { while (!proof.step()) {} }
                catch (PlanningBudget.Exhausted e) {
                    if (e.limit() != PlanningBudget.Limit.SEARCH_LIMIT) throw e;
                }
                if (!enough && first < 0 && cursor.getInt(proof) == rows.size()) first = grant;
                if (proof.blocked()) {
                    published = grant;
                    if (enough || proof.price(0)==null || proof.price(1)==null)
                        throw new AssertionError("Invalid shortage certificate");
                    // Weighted rows after integer division are -x<=-1 and x<=0.
                    // All other rows are x<=i+3. Recheck every nonnegative multiplier.
                    BigInteger cost=ZERO, bound=ZERO;
                    for (int i=0; i<rows.size(); i++) {
                        var price=proof.price(i);
                        if (price==null) continue;
                        if (price.weight().signum()<0) throw new AssertionError("Negative weight");
                        cost=cost.add(i==0 ? price.weight().negate() : price.weight());
                        bound=bound.add(price.weight().multiply(valueOf(i==0 ? -1 : i==1 ? 0 : i+1)));
                    }
                    if (cost.signum()<0 || bound.signum()>=0) throw new AssertionError("Unverified separator");
                }
            }
            if (b.reservedBytes()!=0) throw new AssertionError("Leak "+b.reservedBytes());
        }
        System.out.println(mode+" first_checked="+first+" first_published="+published);
        if (first!=published || (first<0)!=enough) throw new AssertionError("Lost a fully replayed Farkas proof");
    }
}
