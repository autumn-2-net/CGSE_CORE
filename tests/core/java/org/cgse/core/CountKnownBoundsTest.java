// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import org.cgse.core.ExactLinearProgram.Constraint;
import java.util.*;
import java.math.BigInteger;
import static java.math.BigInteger.*;

public final class CountKnownBoundsTest {
    private static void check(boolean okay,String what) {
        if (!okay) throw new AssertionError(what);
    }

    public static void main(String[] args) {
        for (int rhs : new int[]{1,2}) {
            // Locate a real workspace refusal and the adjacent full
            // result. Both must be independent of proof storage.
            long refused = 1024, accepted = 1L << 20;
            check(!reduction(rhs, refused, accepted), "no refusal");
            check(reduction(rhs, accepted, accepted), "missed equation");
            while (accepted - refused > 1) {
                long bytes = (refused + accepted) / 2;
                boolean verified = reduction(rhs, bytes, 1L << 20);
                check(verified == reduction(rhs, bytes, 1), "journal changed a mathematical result");
                if (verified) accepted = bytes;
                else refused = bytes;
            }
            check(!reduction(rhs, refused, 1) && reduction(rhs, accepted, 1), "workspace boundary");
        }
        for (long bytes : new long[]{2432,3072,3967,3968,4608}) dive(bytes);
        System.out.println("Known count intervals survive optional workspace refusal");
    }

    private static PlanningBudget budget(long memory) {
        return new PlanningBudget(0,60_000_000,memory,()->false,System::nanoTime);
    }

    private static boolean reduction(int rhs,long memory,long cap) {
        var low=new BigInteger[]{ZERO,ONE,ZERO}; var high=new BigInteger[]{valueOf(9),valueOf(9),valueOf(9)};
        var b=budget(memory); var journal=new CountProof.Journal(cap); b.proofJournal(journal);
        boolean verified;
        try (var r=new CountReduction(rows(rhs),low,high,b,true)) {
            while (!r.step()) {}
            verified = rhs == 1 ? r.infeasible() : !r.infeasible() && TWO.equals(r.lower()[1]) && TWO.equals(r.upper()[1]);
            check(!r.infeasible() || rhs == 1, "feasible sibling rejected at " + memory);
            if (!r.infeasible()) {
                check((verified?TWO:ONE).equals(r.lower()[1]),"lost floor");
                check((verified?TWO:valueOf(9)).equals(r.upper()[1]),"lost ceiling");
                check(r.upper()[0]!=null&&r.upper()[0].compareTo(high[0])<=0,"unrelated domain widened");
            }
            if (cap==1) check(journal.derivations().isEmpty()&&journal.truncated()==verified,"journal refusal");
            else if (verified) {
                check(journal.derivations().size()==1,"missing Hermite proof");
                var p=journal.derivations().get(0);
                check(CountProof.verify(p,60_000_000)==CountProof.Verdict.VERIFIED,"invalid proof");
                for (var premise:p.axioms()) check(rows(rhs).contains(new Constraint(premise.terms(),premise.upper())),"scope");
            }
            if (rhs==2) {
                var x=new BigInteger[]{valueOf(4),TWO,ZERO};
                for (var row:r.rows()) check(CountBounds.holds(row,x,b),"witness lost");
                check(Arrays.equals(r.expand(x),x),"expansion");
            }
        }
        check(b.reservedBytes()==0,"unreleased memory");
        return verified;
    }

    private static void dive(long memory) {
        var b=budget(memory);
        var p=new ExactRational(valueOf(3),TWO);
        var low=new BigInteger[]{ONE,ONE};var high=new BigInteger[]{TWO,TWO};
        try (var d=new CountDiving(split(),low,high,new ExactRational[]{p,p},b)) {
            while (!d.step()) {}
            var point=d.counts();
            check(point!=null,"missing branch witness");
            for (var row:split()) check(CountBounds.holds(row,point,b),"invalid split witness");
            for (var value:point) check(value.compareTo(ONE)>=0&&value.compareTo(TWO)<=0,"domain");
            check(Arrays.equals(low,new BigInteger[]{ONE,ONE})&&Arrays.equals(high,new BigInteger[]{TWO,TWO}),"caller mutation");
        }
        check(b.reservedBytes()==0,"dive leak");
    }

    static List<Constraint> rows(int rhs) {
        return List.of(new Constraint(Map.of(0,ONE,1,ONE,2,ONE),valueOf(6)),
                new Constraint(Map.of(0,ONE.negate(),1,ONE.negate(),2,ONE.negate()),valueOf(-6)),
                new Constraint(Map.of(0,ONE,1,ONE.negate(),2,ONE),valueOf(rhs)),
                new Constraint(Map.of(0,ONE.negate(),1,ONE,2,ONE.negate()),valueOf(-rhs)));
    }
    static List<Constraint> split() {
        return List.of(new Constraint(Map.of(0,ONE,1,ONE),valueOf(3)),
                new Constraint(Map.of(0,ONE.negate(),1,ONE.negate()),valueOf(-3)));
    }
}
