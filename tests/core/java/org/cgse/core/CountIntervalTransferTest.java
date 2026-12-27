// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.ExactLinearProgram.Constraint;
import java.util.*;
import java.math.BigInteger;
import static java.math.BigInteger.*;

public final class CountIntervalTransferTest {
    public static void main(String[] args) {
        // Refusal, a stopped row before the next coordinate, and a complete
        // sweep are three distinct sources of partial interval information.
        for (long cap : new long[]{1,1L<<20}) {
            var rows=List.of(new Constraint(Map.of(0,ONE.negate()),valueOf(-3)),
                    new Constraint(Map.of(1,ONE.negate()),ONE.shiftLeft(2050).negate()),
                    new Constraint(Map.of(2,ONE),valueOf(7)));
            var b=new PlanningBudget(0,60_000_000,cap,()->false,System::nanoTime);
            var low=new BigInteger[]{ONE,ZERO,TWO}; var high=new BigInteger[]{valueOf(7),null,valueOf(9)};
            try (var pass=CountBounds.propagateInto(low,high,rows,b)) {
                while (!pass.step()) {}
                if (pass.declined()!=(cap==1) || pass.blocked() ||
                        !low[0].equals(cap==1?ONE:valueOf(3)) || !low[2].equals(TWO) || !valueOf(9).equals(high[2]))
                    throw new AssertionError("lost an established interval");
            }
            if (b.reservedBytes()!=0) throw new AssertionError("leak");
        }
        var b=new PlanningBudget(0,60_000_000,1L<<20,()->false,System::nanoTime);
        var rows=List.of(new Constraint(Map.of(0,ONE),ONE));
        try (var pass=CountBounds.propagateInto(new BigInteger[]{TWO},new BigInteger[]{null},rows,b)) {
            while (!pass.step()) {}
            if (!pass.blocked())
                throw new AssertionError("disjoint same-scope intervals accepted");
        }
        if (b.reservedBytes()!=0) throw new AssertionError("leak");
        System.out.println("Partial and declined count-bound transfer passed");
    }
}
