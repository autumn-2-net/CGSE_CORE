// Copyright (c) 2026 autumn
// SPDX-License-Identifier: MPL-2.0

package org.cgse.core;

import java.math.BigInteger;
import java.util.*;
import java.util.function.BooleanSupplier;
import java.util.function.Supplier;

import static java.math.BigInteger.*;

/** Cut just before and immediately after the final original-row audit.
 * Rows have nonzero cost. No budget is left to poll the arm again. */
public final class CountVectorBoundaryTest {
    private record Arm(AutoCloseable owner, BooleanSupplier advance, Supplier<BigInteger[]> receipt) {}
    private record Model(List<ExactLinearProgram.Constraint> rows, BigInteger[] lo, BigInteger[] hi) {
        Arm search(String method, PlanningBudget b) {
            if (method.equals("binary")) {
                var s=new CountCdcl(rows,lo,hi,b,65536);
                return new Arm(s,s::step,s::counts);
            }
            if (method.equals("partition")) {
                var s=new CountPartition(rows,lo,hi,b);
                return new Arm(s,s::step,s::counts);
            }
            CountContinuation s=switch(method) {
                case "mdd" -> new CountDecisionDiagram(rows,lo,hi,b,65536);
                case "split" -> new CountMeetInMiddle(rows,lo,hi,b);
                case "separator" -> new CountSeparator(rows,lo,hi,b);
                case "grouped" -> CountGroupedPartition.create(rows,lo,hi,b,262144);
                case "vector" -> CountVectorPartition.create(rows,lo,hi,b,262144);
                default -> throw new IllegalArgumentException(method);
            };
            if(s==null)throw new AssertionError(method+" not admitted");
            return new Arm(s,s::step,s::counts);
        }
        void check(BigInteger[] x) {
            if(x==null || x.length!=lo.length) throw new AssertionError("missing point");
            for(int i=0;i<x.length;i++)
                if(x[i].compareTo(lo[i])<0 || x[i].compareTo(hi[i])>0)
                    throw new AssertionError("domain");
            for(var row:rows) {
                BigInteger total=ZERO;
                for(var t:row.terms().entrySet()) total=total.add(t.getValue().multiply(x[t.getKey()]));
                if(total.compareTo(row.upper())>0)throw new AssertionError("invalid point");
            }
        }
    }

    private static Model model(String method) {
        // Six sources each contribute a pair. Assign one of each to each bin.
        var rows=new ArrayList<ExactLinearProgram.Constraint>();
        var low=new BigInteger[12]; var high=new BigInteger[12];
        Arrays.fill(low,ZERO);
        if(method.equals("grouped") || method.equals("vector")) {
            Arrays.fill(high,TWO);
            for(int g=0;g<6;g++)
                rows.add(new ExactLinearProgram.Constraint(Map.of(2*g,ONE,2*g+1,ONE),TWO));
            for(int d=0;d<(method.equals("grouped")?1:2);d++) for(int bin=0;bin<2;bin++) {
                var weights=new TreeMap<Integer,BigInteger>();
                BigInteger goal=ZERO;
                for(int g=0;g<6;g++) {
                    var a=valueOf(-(d==0 ? 2+g : 9-g));
                    weights.put(2*g+bin,a);
                    goal=goal.add(a);
                }
                rows.add(new ExactLinearProgram.Constraint(weights,goal));
            }
        } else if (method.equals("separator")) {
            Arrays.fill(high,valueOf(5));
            for(int j=1;j<high.length;j++)
                rows.add(new ExactLinearProgram.Constraint(Map.of(j-1,valueOf(-2),j,valueOf(-3)),valueOf(-7)));
        } else {
            Arrays.fill(high,ONE);
            // Feasible via columns 0 and 11. Last row has twelve checks.
            for(int sign:new int[]{1,-1}) {
                var weights=new TreeMap<Integer,BigInteger>();
                for(int i=0;i<12;i++)weights.put(i,valueOf(sign*(i+1)));
                rows.add(new ExactLinearProgram.Constraint(weights,valueOf(sign*13)));
            }
        }
        return new Model(rows,low,high);
    }

    private record Cut(int step,long cost) {}
    private static Cut replay(String method, Cut cut, boolean shortOne) throws Exception {
        var f=model(method);
        var b=new PlanningBudget(0,8_000_000,8_000_000,8192,64L<<20,()->false,System::nanoTime,true);
        var s=f.search(method,b);
        try(var owner=s.owner()) {
            long previous=0;
            for(int i=1;i<100000;i++) {
                if(cut!=null && i==cut.step()) b.charge(b.remainingWork()-cut.cost()+(shortOne?1:0));
                long before=b.searchWork();
                boolean done;
                try { done=s.advance().getAsBoolean(); }
                catch (PlanningBudget.Exhausted limit) {
                    if(cut==null || !shortOne || limit.limit()!=PlanningBudget.Limit.SEARCH_LIMIT)
                        throw new AssertionError("paid result dropped at "+cut,limit);
                    if(s.receipt().get()!=null)throw new AssertionError("unpaid final check exposed a point");
                    return cut;
                }
                long cost=b.searchWork()-before;
                if(done) {
                    var point=s.receipt().get();
                    if(point==null)throw new AssertionError(method+" declined "+b.diagnostics());
                    f.check(point);
                    if(shortOne)throw new AssertionError("cut missed the verifier");
                    return cost==1 ? new Cut(i-1,previous) : new Cut(i,cost);
                }
                if(s.receipt().get()!=null)throw new AssertionError("published before completion");
                previous=cost;
            }
            throw new AssertionError("nonterminating");
        } finally {
            if (b.reservedBytes()!=0) throw new AssertionError("leaked");
            if(shortOne && s.receipt().get()!=null)throw new AssertionError("close published an unchecked vector");
        }
    }
    public static void main(String[] args)throws Exception {
        for(String method:args.length==0?"binary partition mdd split separator grouped vector".split(" "):args) {
            var cut=replay(method,null,false);
            if(cut.cost()<2)throw new AssertionError("missing final-row charge");
            replay(method,cut,false);
            replay(method,cut,true);
        }
    }
}
