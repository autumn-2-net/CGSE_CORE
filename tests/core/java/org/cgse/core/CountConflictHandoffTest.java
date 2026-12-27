// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.regex.Pattern;
import static java.math.BigInteger.*;

/** Positive certificates versus optional conflict export. Uses only constructors and normal polling. */
public final class CountConflictHandoffTest {
    static final Pattern WITNESS=Pattern.compile("count_boolean@(\\d+): witness;[^|]*learned=([1-9][0-9]*);");
    record Prefix(int step,long paid) {}
    static final class Model {
        final List<ExactLinearProgram.Constraint> rows=new ArrayList<>();
        final BigInteger[] lo, hi;
        final int copies;
        Model(int copies,boolean grouped){
            this.copies=copies;
            int n=5*copies;
            lo=new BigInteger[n+(grouped?4:0)]; hi=new BigInteger[lo.length];
            Arrays.fill(lo,ZERO); Arrays.fill(hi,ONE);
            // Forbid each assignment to y,z,w only if x=1. Their all-halves LP point has positive slack.
            // x is preferred for the first unsatisfied covering row.
            for(int x=0;x<n;x+=5) {
                for(int mask=0;mask<8;mask++){
                    Map<Integer,BigInteger> terms=new TreeMap<>();
                    terms.put(x,ONE);
                    for(int j=0;j<3;j++) terms.put(x+1+j,(mask&(1<<j))!=0 ? ONE : ONE.negate());
                    rows.add(new ExactLinearProgram.Constraint(terms,valueOf(Integer.bitCount(mask))));
                }
                rows.add(new ExactLinearProgram.Constraint(Map.of(x,ONE.negate(),x+4,ONE.negate()),ONE.negate()));
            }
            if(grouped){
                // Equivalent external columns form a real pair of interchangeable source groups.
                rows.add(new ExactLinearProgram.Constraint(Map.of(n,ONE,n+1,ONE),ONE));
                rows.add(new ExactLinearProgram.Constraint(Map.of(n+2,ONE,n+3,ONE),ONE));
                rows.add(new ExactLinearProgram.Constraint(Map.of(n,ONE,n+2,ONE),ZERO));
                rows.add(new ExactLinearProgram.Constraint(Map.of(n+1,ONE,n+3,ONE),ZERO));
            }
        }
        void check(BigInteger[] x, int solved){
            if(x==null || x.length!=lo.length) throw new AssertionError("lost witness");
            int n=solved<copies ? 5*solved : lo.length;
            for(int i=0;i<x.length;i++) {
                if(i<n && !ZERO.equals(x[i]) && !ONE.equals(x[i])) throw new AssertionError("invalid binary value at "+i);
                if(i>=n && x[i]!=null) throw new AssertionError("invented assignment for unsolved component");
            }
            for(var row:rows){
                if(row.terms().keySet().stream().anyMatch(i->i>=n)) continue;
                BigInteger sum=ZERO;
                for(var term:row.terms().entrySet())sum=sum.add(term.getValue().multiply(x[term.getKey()]));
                if(sum.compareTo(row.upper())>0) throw new AssertionError("invalid partial "+Arrays.toString(x));
            }
        }
    }
    static Prefix run(String mode,Prefix cut) {
        boolean parts=mode.equals("component"), group=mode.equals("groups"), narrow=mode.equals("binary");
        var f=new Model(narrow?1:2,group);
        // Keeping the normal admission quota excludes the large optional 131072-byte clique table.
        var b=new PlanningBudget(0,group ? 32_000 : 16_000,2_000_000,0,128L<<10,()->false,System::nanoTime,true);
        try (var q = !parts&&!group ? new CountQuickSolve(f.rows,f.lo,f.hi,b,false,!narrow,narrow?64:262144) : null;
             var c = parts ? new CountComponents(f.rows,f.lo,f.hi,b) : null;
             var g = group ? new CountGroups(f.rows,f.lo,f.hi,b) : null) {
            boolean done=false, exhausted=false;
            int step=0;
            while(!done){
                if(cut!=null && ++step==cut.step()){
                    if(cut.paid()<b.searchWork()) throw new AssertionError("prefix mismatch");
                    b.charge(b.remainingWork()-(cut.paid()-b.searchWork()));
                } else if(cut==null)step++;
                try { done = parts?c.step():group?g.step():q.step(); }
                catch(PlanningBudget.Exhausted ex){exhausted=true; break;}
                if(parts&&WITNESS.matcher(b.diagnostics()).find())break;
            }
            var marker=WITNESS.matcher(b.diagnostics());
            if(!marker.find())throw new AssertionError("no Boolean witness after learned contradiction: "+b.diagnostics());
            long first=Long.parseLong(marker.group(1));
            var conflicts=parts?c.learnedConflicts():group?g.learnedConflicts():q.learnedConflicts();
            var x = parts?c.partial():group?g.counts():q.counts();
            if(parts?c.infeasible():group?g.infeasible():q.infeasible()) throw new AssertionError("feasible input rejected");
            if(exhausted||(!parts&&!done)) throw new AssertionError("verified candidate displaced by optional conflict export: "+b.diagnostics());
            f.check(x,parts?1:f.copies);
            // All learned assumptions in this fixture cover a single unmapped binary literal.
            long export=0;
            for(var conflict:conflicts) for(var row:conflict.assumptions()){
                if(row.terms().size()!=1) throw new AssertionError("expected a copied literal");
                export+=2;
            }
            long required=(parts||narrow)?first:b.searchWork()-export;
            return new Prefix(step,required);
        } finally {
            if(b.reservedBytes()!=0)throw new AssertionError("leak "+b.reservedBytes());
        }
    }
    public static void main(String[] args) {
        if (args.length == 0) {
            for (var mode : "component binary quick groups".split(" ")) main(new String[]{mode});
            return;
        }

        var ref=run(args[0],null);
        run(args[0],ref);
    }
}
