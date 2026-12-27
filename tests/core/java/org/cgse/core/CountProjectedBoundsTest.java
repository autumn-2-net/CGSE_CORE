// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import org.cgse.core.ExactLinearProgram.Constraint;
import static java.math.BigInteger.*;
import static org.cgse.core.CountEqualityProjectionTest.*;

/** Large ambient dimensions must not restart propagation on unrelated rows. */
public final class CountProjectedBoundsTest {
    public static void main(String[] args) {
        for (int rhs : new int[]{1,2}) for (boolean multi : new boolean[]{false,true}) {
            exercise(rhs,multi,0,9,GRANT,BYTES,1L<<20);
            exercise(rhs,multi,0,-1,GRANT,BYTES,1);
        }
        exercise(2,false,3,9,GRANT,BYTES,1L<<20);
        exercise(2,false,0,1,GRANT,BYTES,1L<<20);
        for (int r : new int[]{1,2}) for (long memory : new long[]{750000,788000})
            exercise(r,false,0,9,GRANT,memory,1L<<20);
        appendedPairs();
        shifted();
        System.out.println("Projected count bounds and contradiction checks passed");
    }

    private static void exercise(int rhs, boolean multi, int lowY, int highY, long work, long memory, long cap) {
        var rows=input(N, highY<0?1026:1025,rhs,true);
        rows.subList(4,4+2*N).clear();
        if (multi) for (int i=0;i<4;i++) {
            var terms=new TreeMap<>(rows.get(i).terms());
            terms.put(91,terms.get(92));
            rows.set(i,new Constraint(terms,rows.get(i).upper()));
        }
        var low=new BigInteger[N]; var high=new BigInteger[N];
        Arrays.fill(low,ZERO); Arrays.fill(high,TWO);
        high[3]=high[N-1]=valueOf(9);
        low[92]=valueOf(lowY); high[92]=highY<0?null:valueOf(highY);
        var b=budget(work,memory); var journal=new CountProof.Journal(cap); b.proofJournal(journal);
        try (var reduction=new CountReduction(rows,low,high,b,true)) {
            while (!reduction.step()) {}
            boolean impossible=rhs==1||lowY>2||highY>=0&&highY<2;
            check(reduction.infeasible()==impossible,"wrong status");
            if (!impossible) {
                check(TWO.equals(reduction.upper()[92]),"multi-column upper endpoint");
                check(reduction.lower()[92].equals(multi?ZERO:TWO),"wrong lower endpoint");
                checkWitness(rows,reduction.rows(),N,4,2);
            }
            if (cap==1) {
                check(journal.truncated()&&journal.derivations().isEmpty(),"unexpected archive admission");
            } else {
                check(journal.derivations().size()==1,"missing proof");
                var proof=journal.derivations().get(0);
                check(CountProof.verify(proof,GRANT)==CountProof.Verdict.VERIFIED,"invalid steps");
                if (rhs==1) {
                    var steps=new ArrayList<>(proof.steps());
                    var end=steps.remove(steps.size()-1);
                    check(end.consequence().terms().isEmpty()&&end.consequence().upper().equals(ONE.negate()),
                            "missing replayable rounded contradiction");
                    steps.add(new CountProof.Combination(Map.of(end.parents().keySet().iterator().next(),ONE),ONE,end.consequence()));
                    var forged=new CountProof.Derivation(proof.scope(),proof.variables(),proof.axioms(),steps);
                    check(CountProof.verify(forged,GRANT)==CountProof.Verdict.INVALID,"accepted one-sided contradiction");
                }
            }
        }
        check(b.reservedBytes()==0,"leaked reduction");
    }

    private static void appendedPairs() {
        // The compiled prefix lacks pairs. Appending constraints must
        // invalidate a cached negative screen before the second invocation.
        int n=513;
        var low=new BigInteger[n]; var high=new BigInteger[n];
        Arrays.fill(low,ZERO); Arrays.fill(high,TWO);
        var b=budget(GRANT,BYTES);
        try (var reduction=new CountReduction(List.of(),low,high,b)) {
            while (!reduction.step()) {}
            var before=b.searchTicks();
            try (var c=new CountCongruence(reduction.rows(),n,b)) {
                check(c.step()&&!c.infeasible(),"box rejection");
            }
            check(b.searchTicks()==before,"rescanned compiled bounds");
            reduction.rows().addAll(input(n,4,1,true));
            for (boolean congruence:new boolean[]{false,true}) {
                var out=run(reduction.rows(),n,congruence,budget(GRANT,BYTES),null);
                check(congruence?out.negative():!out.cuts().isEmpty(),"stale cached screen");
            }
        }
        check(b.reservedBytes()==0,"box leak");
    }

    private static void shifted() {
        // Previous reductions may eliminate a coordinate before the two
        // equalities. The checked proof uses reduced coordinates and the
        // reconstructed point must satisfy the original model.
        int n=N+1;
        var rows=input(N,1025,2,true);
        rows.subList(4,4+2*N).clear();
        rows.add(new Constraint(Map.of(0,ONE,1,ONE.negate()),ONE.negate()));
        rows.add(new Constraint(Map.of(0,ONE.negate(),1,ONE),ONE));
        var low=new BigInteger[n]; var high=new BigInteger[n];
        Arrays.fill(low,ZERO); Arrays.fill(high,TWO);
        high[3]=high[92]=high[96]=valueOf(9);
        var b=budget(GRANT,BYTES); var j=new CountProof.Journal(1L<<20); b.proofJournal(j);
        try (var reduction=new CountReduction(rows,low,high,b,true)) {
            while (!reduction.step()) {}
            check(!reduction.infeasible()&&reduction.variables()==N,"coordinate elimination");
            int[] ids=reduction.representatives();
            int y=Arrays.binarySearch(ids,92);
            check(y!=92&&reduction.lower()[y].equals(TWO)&&TWO.equals(reduction.upper()[y]),"wrong projected y");
            var witness=low.clone(); witness[1]=ONE; witness[3]=valueOf(4); witness[92]=TWO;
            var reduced=Arrays.stream(ids).mapToObj(i->witness[i]).toArray(BigInteger[]::new);
            check(Arrays.equals(reduction.expand(reduced),witness),"invalid original reconstruction");
            for (var row:rows) check(CountBounds.holds(row,witness,b),"original witness");
            for (var row:reduction.rows()) check(CountBounds.holds(row,reduced,b),"reduced witness");
            var p=j.derivations().get(0);
            check(p.variables()==N&&CountProof.verify(p,GRANT)==CountProof.Verdict.VERIFIED,"incorrect proof coordinates");
            for (var premise:p.axioms())
                check(reduction.rows().contains(new Constraint(premise.terms(),premise.upper())),"foreign axiom");
        }
        check(b.reservedBytes()==0,"shift leak");
    }
}
